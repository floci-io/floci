package io.floci.aws.services.bedrockruntime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.bedrockruntime.backend.BedrockBackend;
import io.floci.aws.services.bedrockruntime.backend.CliBackend;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelResult;
import io.floci.aws.services.bedrockruntime.backend.ProxyBackend;
import io.floci.aws.services.bedrockruntime.backend.StubBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.function.Consumer;

/**
 * Thin orchestration layer for Bedrock Runtime: delegates Converse, ConverseStream, InvokeModel and
 * InvokeModelWithResponseStream to the backend selected by {@code floci.services.bedrock-runtime.backend}.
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

    public ObjectNode buildConverseResponse(String modelId, ObjectNode bedrockRequest, String region) {
        if (guarded(bedrockRequest)) {
            return new ConverseGuardrail(guardrails, region, objectMapper, bedrockRequest)
                    .converse(bedrockRequest, request -> backend().converse(modelId, request));
        }
        return backend().converse(modelId, bedrockRequest);
    }

    public InvokeModelResult buildInvokeModelResponse(String modelId, byte[] body) {
        return backend().invokeModel(modelId, body);
    }

    public Consumer<OutputStream> buildConverseStreamResponse(String modelId, ObjectNode bedrockRequest,
            String region) {
        if (guarded(bedrockRequest)) {
            return new ConverseGuardrail(guardrails, region, objectMapper, bedrockRequest)
                    .converseStream(bedrockRequest, request -> backend().converseStream(modelId, request));
        }
        return backend().converseStream(modelId, bedrockRequest);
    }

    private boolean guarded(ObjectNode bedrockRequest) {
        return config.services().bedrockRuntime().guardrails().enabled() && ConverseGuardrail.requested(bedrockRequest);
    }

    public int countTokens(String modelId, ObjectNode bedrockRequest, ObjectMapper objectMapper) {
        return BedrockTokenCounter.countTokens(bedrockRequest, objectMapper);
    }

    public Consumer<OutputStream> buildInvokeModelWithResponseStreamResponse(String modelId, byte[] body) {
        return backend().invokeModelWithResponseStream(modelId, body);
    }

    private BedrockBackend backend() {
        String backend = config.services().bedrockRuntime().backend();
        if ("proxy".equalsIgnoreCase(backend)) {
            return proxyBackend;
        }
        if ("cli".equalsIgnoreCase(backend)) {
            return cliBackend;
        }
        if (!"stub".equalsIgnoreCase(backend)) {
            LOG.warnv("Unrecognized floci.services.bedrock-runtime.backend value \"{0}\"; falling back to stub. "
                    + "Expected \"stub\", \"proxy\" or \"cli\".", backend);
        }
        return stubBackend;
    }
}

package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelResult;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.function.Consumer;

import static io.floci.aws.services.bedrockruntime.backend.BedrockValidationErrors.invalid;

/**
 * AWS Bedrock Runtime REST JSON endpoints.
 *
 * Real Bedrock Runtime uses {@code POST /model/{modelId}/converse} and
 * {@code POST /model/{modelId}/invoke} against the
 * {@code bedrock-runtime.<region>.amazonaws.com} host. Floci routes all
 * hostnames to port 4566, so path-based dispatch is sufficient.
 *
 * Returns dummy responses only: no real model inference.
 */
@Path("/model")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class BedrockRuntimeController {

    private static final Logger LOG = Logger.getLogger(BedrockRuntimeController.class);
    private static final String INPUT_TOKEN_COUNT_HEADER = "X-Amzn-Bedrock-Input-Token-Count";
    private static final String OUTPUT_TOKEN_COUNT_HEADER = "X-Amzn-Bedrock-Output-Token-Count";
    private static final String CACHE_READ_INPUT_TOKEN_COUNT_HEADER = "X-Amzn-Bedrock-Cache-Read-Input-Token-Count";
    private static final String CACHE_WRITE_INPUT_TOKEN_COUNT_HEADER = "X-Amzn-Bedrock-Cache-Write-Input-Token-Count";
    private static final String INVOCATION_LATENCY_HEADER = "X-Amzn-Bedrock-Invocation-Latency";
    private static final String GUARDRAIL_IDENTIFIER_HEADER = "X-Amzn-Bedrock-GuardrailIdentifier";
    private static final String GUARDRAIL_VERSION_HEADER = "X-Amzn-Bedrock-GuardrailVersion";
    private static final String TRACE_HEADER = "X-Amzn-Bedrock-Trace";

    private final BedrockRuntimeService service;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockRuntimeController(BedrockRuntimeService service, ObjectMapper objectMapper,
            RegionResolver regionResolver) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
    }

    @POST
    @Blocking
    @Path("/{modelId:.+}/converse")
    public Response converse(@PathParam("modelId") String modelId, @Context HttpHeaders headers, String body) {
        ObjectNode request = readRequest(modelId, body);

        JsonNode messages = validateMessages(request);
        ConverseToolValidator.validate(request);

        ObjectNode response = service.buildConverseResponse(modelId, request, regionResolver.resolveRegion(headers));
        LOG.debugv("Bedrock Converse: modelId={0}, messages={1}", modelId, messages.size());
        return Response.ok(response).build();
    }

    @POST
    @Blocking
    @Path("/{modelId:.+}/invoke")
    @Consumes(MediaType.WILDCARD)
    public Response invokeModel(@PathParam("modelId") String modelId, @Context HttpHeaders headers, byte[] body) {
        InvokeModelRequestShapes.checkTrace("InvokeModel", headers.getHeaderString(TRACE_HEADER));
        if (modelId == null || modelId.isBlank()) {
            throw invalid("modelId is required.");
        }
        // Bedrock InvokeModel bodies are model-specific opaque blobs; do not parse.
        InvokeModelResult result = service.buildInvokeModelResponse(modelId, body, guardrailHeaders(headers),
                () -> regionResolver.resolveRegion(headers));
        LOG.debugv("Bedrock InvokeModel: modelId={0}, bodyBytes={1}",
                modelId, body == null ? 0 : body.length);
        InvokeModelResult.Metrics metrics = result.metrics();
        return Response.ok(result.body(), MediaType.APPLICATION_JSON)
                .header(INPUT_TOKEN_COUNT_HEADER, metrics.inputTokenCount())
                .header(OUTPUT_TOKEN_COUNT_HEADER, metrics.outputTokenCount())
                .header(CACHE_READ_INPUT_TOKEN_COUNT_HEADER, metrics.cacheReadInputTokenCount())
                .header(CACHE_WRITE_INPUT_TOKEN_COUNT_HEADER, metrics.cacheWriteInputTokenCount())
                .header(INVOCATION_LATENCY_HEADER, metrics.invocationLatencyMs())
                .build();
    }

    /**
     * Only the {@code cli} backend streams an answer; the others reject the request with 501 (see
     * {@link io.floci.aws.services.bedrockruntime.backend.BedrockBackend#invokeModelWithResponseStream}).
     */
    @POST
    @Blocking
    @Path("/{modelId:.+}/invoke-with-response-stream")
    @Consumes(MediaType.WILDCARD)
    public Response invokeModelWithResponseStream(@PathParam("modelId") String modelId, @Context HttpHeaders headers,
            byte[] body) {
        InvokeModelRequestShapes.checkTrace("InvokeModelWithResponseStream", headers.getHeaderString(TRACE_HEADER));
        Consumer<OutputStream> stream = service.buildInvokeModelWithResponseStreamResponse(modelId, body,
                guardrailHeaders(headers), () -> regionResolver.resolveRegion(headers));
        LOG.debugv("Bedrock InvokeModelWithResponseStream: modelId={0}, bodyBytes={1}",
                modelId, body == null ? 0 : body.length);
        return Response.ok(streaming(stream))
                .header("Content-Type", "application/vnd.amazon.eventstream")
                .header("X-Amzn-Bedrock-Content-Type", MediaType.APPLICATION_JSON)
                .build();
    }

    @POST
    @Blocking
    @Path("/{modelId:.+}/converse-stream")
    @Consumes(MediaType.WILDCARD)
    public Response converseStream(@PathParam("modelId") String modelId, @Context HttpHeaders headers,
            String body) {
        ObjectNode request = readRequest(modelId, body);

        JsonNode messages = validateMessages(request);
        ConverseToolValidator.validate(request);

        Consumer<OutputStream> stream = service.buildConverseStreamResponse(modelId, request,
                regionResolver.resolveRegion(headers));
        LOG.debugv("Bedrock Converse Stream: modelId={0}, messages={1}", modelId, messages.size());
        return Response.ok(streaming(stream))
                .header("Content-Type", "application/vnd.amazon.eventstream")
                .build();
    }

    @POST
    @Blocking
    @Path("/{modelId:.+}/count-tokens")
    public Response countTokens(@PathParam("modelId") String modelId, String body) {
        ObjectNode request = readRequest(modelId, body);
        int inputTokens = service.countTokens(modelId, request, objectMapper);
        ObjectNode response = objectMapper.createObjectNode().put("inputTokens", inputTokens);
        LOG.debugv("Bedrock CountTokens: modelId={0}, inputTokens={1}", modelId, inputTokens);
        return Response.ok(response).build();
    }

    private static InvokeModelGuard.Headers guardrailHeaders(HttpHeaders headers) {
        return new InvokeModelGuard.Headers(headers.getHeaderString(GUARDRAIL_IDENTIFIER_HEADER),
                headers.getHeaderString(GUARDRAIL_VERSION_HEADER), headers.getHeaderString(TRACE_HEADER));
    }

    private static GenericEntity<StreamingOutput> streaming(Consumer<OutputStream> stream) {
        return new GenericEntity<>(stream::accept, StreamingOutput.class);
    }

    static JsonNode validateMessages(JsonNode request) {
        JsonNode messages = request.path("messages");
        if (!messages.isArray() || messages.isEmpty()) {
            throw invalid("messages is required and must be a non-empty array.");
        }
        return messages;
    }

    private ObjectNode readRequest(String modelId, String body) {
        if (modelId == null || modelId.isBlank()) {
            throw invalid("modelId is required.");
        }

        try {
            return body == null || body.isBlank()
                    ? objectMapper.createObjectNode()
                    : (ObjectNode) objectMapper.readTree(body);
        } catch (Exception e) {
            throw invalid("Malformed request body: " + e.getMessage());
        }
    }
}

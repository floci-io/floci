package io.floci.aws.services.lambda;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;

/**
 * Lambda recursion config endpoints.
 *
 * PutFunctionRecursionConfig: PUT /2024-08-31/functions/{FunctionName}/recursion-config
 * GetFunctionRecursionConfig: GET /2024-08-31/functions/{FunctionName}/recursion-config
 *
 * {@code Allow} lifts the bound {@link LambdaInvocationChain} puts on a chain of asynchronous
 * invocations; {@code Terminate}, the default, keeps it.
 */
@Path("/2024-08-31/functions/{functionName}/recursion-config")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class LambdaRecursionConfigController {

    private static final String RECURSIVE_LOOP = "RecursiveLoop";
    private static final List<String> RECURSIVE_LOOP_VALUES = List.of("Allow", "Terminate");

    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaRecursionConfigController(LambdaService lambdaService,
                                           RegionResolver regionResolver,
                                           ObjectMapper objectMapper) {
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @PUT
    public Response putFunctionRecursionConfig(@Context HttpHeaders headers,
                                               @PathParam("functionName") String functionName,
                                               String body) {
        String region = regionResolver.resolveRegion(headers);
        String recursiveLoop = recursiveLoopOf(body);
        return response(lambdaService.putFunctionRecursionConfig(region, functionName, recursiveLoop));
    }

    @GET
    public Response getFunctionRecursionConfig(@Context HttpHeaders headers,
                                               @PathParam("functionName") String functionName) {
        String region = regionResolver.resolveRegion(headers);
        return response(lambdaService.getFunctionRecursionConfig(region, functionName));
    }

    private String recursiveLoopOf(String body) {
        JsonNode request;
        try {
            request = objectMapper.readTree(body == null ? "" : body);
        } catch (JsonProcessingException e) {
            throw new AwsException("InvalidRequestContentException",
                    "Could not parse request body into json: " + e.getOriginalMessage(), 400);
        }
        JsonNode value = request == null ? null : request.get(RECURSIVE_LOOP);
        if (value == null || value.isNull()) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("recursiveLoop"));
        }
        String recursiveLoop = value.asText();
        if (!value.isTextual() || !RECURSIVE_LOOP_VALUES.contains(recursiveLoop)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(recursiveLoop, "recursiveLoop", RECURSIVE_LOOP_VALUES));
        }
        return recursiveLoop;
    }

    private Response response(String recursiveLoop) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put(RECURSIVE_LOOP, recursiveLoop);
        return Response.ok(root).build();
    }
}

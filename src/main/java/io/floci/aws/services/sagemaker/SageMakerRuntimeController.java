package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsEventStreamWriter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sagemaker.SageMakerAsyncInference.Accepted;
import io.floci.aws.services.sagemaker.SageMakerAsyncInference.Request;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.StreamedReply;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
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
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@Path("/endpoints")
public class SageMakerRuntimeController {

    private static final String PREFIX = "X-Amzn-SageMaker-";

    private final SageMakerRuntimeInvoker invoker;
    private final SageMakerAsyncInference asyncInference;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SageMakerRuntimeController(SageMakerRuntimeInvoker invoker, SageMakerAsyncInference asyncInference,
                                      RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.invoker = invoker;
        this.asyncInference = asyncInference;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/{endpointName}/invocations")
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.WILDCARD)
    public Response invoke(@PathParam("endpointName") String endpointName,
                           @HeaderParam("Content-Type") String contentType,
                           @HeaderParam("Accept") String accept,
                           @HeaderParam(SageMakerRuntimeInvoker.TARGET_MODEL_HEADER) String targetModel,
                           @HeaderParam(SageMakerRuntimeInvoker.TARGET_VARIANT_HEADER) String targetVariant,
                           @Context HttpHeaders headers,
                           byte[] body) {
        try {
            Reply reply = invoker.invoke(regionResolver.getAccountId(), regionResolver.resolveRegion(headers),
                    endpointName, new Invocation(contentType, accept, targetModel, body), targetVariant);
            Response.ResponseBuilder out = Response.status(reply.statusCode()).entity(reply.body());
            if (reply.contentType() != null) {
                out.type(reply.contentType());
            }
            if (isHeaderSafe(reply.variant())) {
                out.header(SageMakerRuntimeInvoker.INVOKED_VARIANT_HEADER, reply.variant());
            }
            return out.build();
        } catch (SageMakerModelErrorException e) {
            return error(424, modelError(e));
        } catch (AwsException e) {
            return error(e.getHttpStatus(), Map.of("__type", e.getErrorCode(), "message", e.getMessage()));
        }
    }

    @POST
    @Path("/{endpointName}/invocations-response-stream")
    @RunOnVirtualThread
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.WILDCARD)
    public Response invokeWithResponseStream(
            @PathParam("endpointName") String endpointName,
            @HeaderParam("Content-Type") String contentType,
            @HeaderParam("X-Amzn-SageMaker-Accept") String accept,
            @HeaderParam(SageMakerRuntimeInvoker.CUSTOM_ATTRIBUTES_HEADER) String customAttributes,
            @HeaderParam(SageMakerRuntimeInvoker.TARGET_VARIANT_HEADER) String targetVariant,
            @Context HttpHeaders headers,
            byte[] body) {
        try {
            StreamedReply reply = invoker.stream(regionResolver.getAccountId(), regionResolver.resolveRegion(headers),
                    endpointName, new Invocation(contentType, accept, null, body), customAttributes, targetVariant);
            // A client that is already gone can skip the stream, whose end is what closes the container's answer.
            CurrentRequestManager.get().registerCompletionCallback(
                    ignored -> SageMakerResponseStream.close(reply.body()));
            Response.ResponseBuilder out = Response.ok(
                            new GenericEntity<>(new SageMakerResponseStream(objectMapper, reply.body(),
                                    reply.timeLeft()), StreamingOutput.class))
                    .type(AwsEventStreamWriter.MEDIA_TYPE);
            if (reply.customAttributes() != null) {
                out.header(SageMakerRuntimeInvoker.CUSTOM_ATTRIBUTES_HEADER, reply.customAttributes());
            }
            if (reply.contentType() != null) {
                out.header("X-Amzn-SageMaker-Content-Type", reply.contentType());
            }
            if (isHeaderSafe(reply.variant())) {
                out.header(SageMakerRuntimeInvoker.INVOKED_VARIANT_HEADER, reply.variant());
            }
            return out.build();
        } catch (SageMakerModelErrorException e) {
            return error(424, modelError(e));
        } catch (AwsException e) {
            return error(e.getHttpStatus(), Map.of("__type", e.getErrorCode(), "message", e.getMessage()));
        }
    }

    @POST
    @Path("/{endpointName}/async-invocations")
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.WILDCARD)
    public Response invokeAsync(@PathParam("endpointName") String endpointName, @Context HttpHeaders headers,
                                byte[] body) {
        try {
            ObjectNode members = objectMapper.createObjectNode().put("EndpointName", endpointName);
            for (String member : List.of("Accept", "InferenceId", "InputLocation", "S3OutputPathExtension", "Filename")) {
                JsonNodes.putIfPresent(members, member, headers.getHeaderString(headerOf(member)));
            }
            JsonNodes.putIfPresent(members, "ContentType", headers.getHeaderString(PREFIX + "Content-Type"));
            JsonNodes.putIfPresent(members, "CustomAttributes",
                    headers.getHeaderString(SageMakerRuntimeInvoker.CUSTOM_ATTRIBUTES_HEADER));
            Duration timeInQueue = seconds(members, "RequestTTLSeconds", headers,
                    SageMakerAsyncInference.DEFAULT_TIME_IN_QUEUE);
            Duration timeout = seconds(members, "InvocationTimeoutSeconds", headers,
                    SageMakerAsyncInference.DEFAULT_INVOCATION_TIMEOUT);
            if (body != null) {
                members.put("Body", body);
            }
            SageMakerRequestShapes.checkInvokeEndpointAsync(members);
            Accepted accepted = asyncInference.invoke(regionResolver.getAccountId(),
                    regionResolver.resolveRegion(headers), endpointName,
                    new Request(text(members, "ContentType"), text(members, "Accept"),
                            text(members, "CustomAttributes"), text(members, "InferenceId"),
                            text(members, "InputLocation"), text(members, "S3OutputPathExtension"),
                            text(members, "Filename"), timeInQueue, timeout, body));
            Response.ResponseBuilder out = Response.status(202).type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("InferenceId", accepted.inferenceId()));
            if (accepted.outputLocation() != null) {
                out.header(PREFIX + "OutputLocation", accepted.outputLocation());
            }
            if (accepted.failureLocation() != null) {
                out.header(PREFIX + "FailureLocation", accepted.failureLocation());
            }
            return out.build();
        } catch (AwsException e) {
            return error(e.getHttpStatus(), Map.of("__type", e.getErrorCode(), "message", e.getMessage()));
        }
    }

    private static String headerOf(String member) {
        return PREFIX + ("InferenceId".equals(member) ? "Inference-Id" : member);
    }

    private static String text(ObjectNode members, String member) {
        return SageMakerService.text(members, member);
    }

    /** Reads a member of whole seconds into {@code members}, for its bounds to be checked with the others. */
    private static Duration seconds(ObjectNode members, String member, HttpHeaders headers, Duration otherwise) {
        String value = headers.getHeaderString(PREFIX + member);
        if (value == null) {
            return otherwise;
        }
        try {
            int seconds = Integer.parseInt(value.trim());
            members.put(member, seconds);
            return Duration.ofSeconds(seconds);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", member + " must be a whole number: " + value, 400);
        }
    }

    // SageMaker Runtime maps model-container 4xx and 5xx responses to ModelError (HTTP 424).
    private static Map<String, Object> modelError(SageMakerModelErrorException e) {
        if (e.originalStatusCode() == null) {
            return Map.of("__type", "ModelError", "message", e.getMessage());
        }
        return Map.of("__type", "ModelError", "Message", e.getMessage(),
                "OriginalStatusCode", e.originalStatusCode(), "OriginalMessage", e.originalMessage());
    }

    /** A stored variant name is not validated on creation, so one a header cannot carry is left out of the reply. */
    private static boolean isHeaderSafe(String value) {
        return value != null && value.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
    }

    private static Response error(int status, Map<String, Object> entity) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(entity).build();
    }
}

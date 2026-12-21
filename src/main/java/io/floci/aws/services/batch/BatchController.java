package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.WILDCARD)
public class BatchController {

    private static final Logger LOG = Logger.getLogger(BatchController.class);

    private final BatchService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public BatchController(BatchService service, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/v1/createcomputeenvironment")
    public Response createComputeEnvironment(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.createComputeEnvironment(request, region)).build());
    }

    @POST
    @Path("/v1/describecomputeenvironments")
    public Response describeComputeEnvironments(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.describeComputeEnvironments(request)).build());
    }

    @POST
    @Path("/v1/updatecomputeenvironment")
    public Response updateComputeEnvironment(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.updateComputeEnvironment(request)).build());
    }

    @POST
    @Path("/v1/deletecomputeenvironment")
    public Response deleteComputeEnvironment(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.deleteComputeEnvironment(request)).build());
    }

    @POST
    @Path("/v1/createjobqueue")
    public Response createJobQueue(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.createJobQueue(request, region)).build());
    }

    @POST
    @Path("/v1/updatejobqueue")
    public Response updateJobQueue(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.updateJobQueue(request)).build());
    }

    @POST
    @Path("/v1/deletejobqueue")
    public Response deleteJobQueue(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.deleteJobQueue(request)).build());
    }

    @POST
    @Path("/v1/describejobqueues")
    public Response describeJobQueues(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.describeJobQueues(request)).build());
    }

    @POST
    @Path("/v1/createschedulingpolicy")
    public Response createSchedulingPolicy(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.createSchedulingPolicy(request, region)).build());
    }

    @POST
    @Path("/v1/describeschedulingpolicies")
    public Response describeSchedulingPolicies(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.describeSchedulingPolicies(request)).build());
    }

    @POST
    @Path("/v1/listschedulingpolicies")
    public Response listSchedulingPolicies(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.listSchedulingPolicies(request)).build());
    }

    @POST
    @Path("/v1/updateschedulingpolicy")
    public Response updateSchedulingPolicy(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.updateSchedulingPolicy(request)).build());
    }

    @POST
    @Path("/v1/deleteschedulingpolicy")
    public Response deleteSchedulingPolicy(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.deleteSchedulingPolicy(request)).build());
    }

    @POST
    @Path("/v1/registerjobdefinition")
    public Response registerJobDefinition(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.registerJobDefinition(request, region)).build());
    }

    @POST
    @Path("/v1/deregisterjobdefinition")
    public Response deregisterJobDefinition(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.deregisterJobDefinition(request)).build());
    }

    @POST
    @Path("/v1/describejobdefinitions")
    public Response describeJobDefinitions(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.describeJobDefinitions(request)).build());
    }

    @POST
    @Path("/v1/submitjob")
    public Response submitJob(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.submitJob(request, region)).build());
    }

    @POST
    @Path("/v1/canceljob")
    public Response cancelJob(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.cancelJob(request)).build());
    }

    @POST
    @Path("/v1/terminatejob")
    public Response terminateJob(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.terminateJob(request)).build());
    }

    @POST
    @Path("/v1/describejobs")
    public Response describeJobs(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.describeJobs(request)).build(), true);
    }

    @POST
    @Path("/v1/listjobs")
    public Response listJobs(@Context HttpHeaders headers, String body) {
        return handle(headers, body, (request, region) ->
                Response.ok(service.listJobs(request)).build(), true);
    }

    private Response handle(HttpHeaders headers, String body, Handler handler) {
        return handle(headers, body, handler, false);
    }

    private Response handle(HttpHeaders headers, String body, Handler handler, boolean batchErrorEnvelope) {
        try {
            JsonNode request = body == null || body.isBlank()
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(body);
            return handler.handle(request, regionResolver.resolveRegion(headers));
        } catch (AwsException e) {
            return renderError(e.getHttpStatus(), e.getErrorCode(), e.getMessage(), batchErrorEnvelope);
        } catch (JacksonException e) {
            return renderError(400, "ClientException", "Malformed JSON request body.", batchErrorEnvelope);
        } catch (Exception e) {
            LOG.error("Error processing AWS Batch request", e);
            return error(500, "ServerException", e.getMessage());
        }
    }

    private static Response renderError(int status, String code, String message, boolean batchErrorEnvelope) {
        return batchErrorEnvelope && "ClientException".equals(code)
                ? batchClientError(status, code, message)
                : error(status, code, message);
    }

    private static Response error(int status, String code, String message) {
        return error(status, code, message, null);
    }

    private static Response error(int status, String code, String message, String requestId) {
        Response.ResponseBuilder response = Response.status(status)
                .type(MediaType.APPLICATION_JSON)
                .header("X-Amzn-Errortype", code)
                .entity(new AwsErrorResponse(code, message));
        if (requestId != null) {
            response.header("x-amzn-RequestId", requestId);
        }
        return response.build();
    }

    private static Response batchClientError(int status, String code, String reason) {
        String requestId = UUID.randomUUID().toString();
        return error(status, code,
                "Error executing request, Exception : %s, RequestId: %s".formatted(reason, requestId), requestId);
    }

    @FunctionalInterface
    private interface Handler {
        Response handle(JsonNode request, String region);
    }
}

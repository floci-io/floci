package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The batch inference operations of the Amazon Bedrock control plane. */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class BatchInferenceController {

    private final BatchInferenceService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public BatchInferenceController(BatchInferenceService service, RegionResolver regionResolver,
                                    ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/model-invocation-job")
    public Response createModelInvocationJob(@Context HttpHeaders headers, String body) {
        String jobArn = service.create(BedrockController.readTree(objectMapper, body),
                regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode().put("jobArn", jobArn)).build();
    }

    @GET
    @Path("/model-invocation-job/{jobIdentifier: .+}")
    public Response getModelInvocationJob(@PathParam("jobIdentifier") String jobIdentifier,
                                          @Context HttpHeaders headers) {
        return Response.ok(jobNode(service.get(jobIdentifier, regionResolver.resolveRegion(headers)))).build();
    }

    @POST
    @Path("/model-invocation-job/{jobIdentifier: .+}/stop")
    @Consumes(MediaType.WILDCARD)
    public Response stopModelInvocationJob(@PathParam("jobIdentifier") String jobIdentifier,
                                           @Context HttpHeaders headers) {
        service.stop(jobIdentifier, regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @GET
    @Path("/model-invocation-jobs")
    public Response listModelInvocationJobs(@QueryParam("submitTimeAfter") String submitTimeAfter,
                                            @QueryParam("submitTimeBefore") String submitTimeBefore,
                                            @QueryParam("statusEquals") String statusEquals,
                                            @QueryParam("nameContains") String nameContains,
                                            @QueryParam("maxResults") String maxResults,
                                            @QueryParam("nextToken") String nextToken,
                                            @QueryParam("sortBy") String sortBy,
                                            @QueryParam("sortOrder") String sortOrder,
                                            @Context HttpHeaders headers) {
        PaginatedResult<ModelInvocationJob> page = service.list(new BatchInferenceService.Listing(submitTimeAfter,
                submitTimeBefore, statusEquals, nameContains, maxResults, nextToken, sortBy, sortOrder),
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("invocationJobSummaries");
        page.items().forEach(job -> summaries.add(jobNode(job)));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    /** A job as GetModelInvocationJob answers it; ModelInvocationJobSummary has the same members. */
    private ObjectNode jobNode(ModelInvocationJob job) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("jobArn", job.getJobArn());
        node.put("jobName", job.getJobName());
        node.put("modelId", job.getModelId());
        JsonNodes.putIfPresent(node, "clientRequestToken", job.getClientRequestToken());
        node.put("roleArn", job.getRoleArn());
        node.put("status", job.getStatus());
        JsonNodes.putIfPresent(node, "message", job.getMessage());
        node.put("submitTime", BedrockController.iso8601(job.getSubmitTime()));
        node.put("lastModifiedTime", BedrockController.iso8601(job.getLastModifiedTime()));
        if (job.getEndTime() != null) {
            node.put("endTime", BedrockController.iso8601(job.getEndTime()));
        }
        node.set("inputDataConfig", job.getInputDataConfig());
        node.set("outputDataConfig", job.getOutputDataConfig());
        if (job.getVpcConfig() != null) {
            node.set("vpcConfig", job.getVpcConfig());
        }
        node.put("timeoutDurationInHours", job.getTimeoutDurationInHours());
        node.put("jobExpirationTime", BedrockController.iso8601(job.getJobExpirationTime()));
        node.put("modelInvocationType", job.getModelInvocationType());
        node.put("totalRecordCount", job.getTotalRecordCount());
        node.put("processedRecordCount", job.getProcessedRecordCount());
        node.put("successRecordCount", job.getSuccessRecordCount());
        node.put("errorRecordCount", job.getErrorRecordCount());
        return node;
    }
}

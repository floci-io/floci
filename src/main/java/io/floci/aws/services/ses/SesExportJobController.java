package io.floci.aws.services.ses;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ses.model.ExportJob;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static io.floci.aws.services.ses.SesV2Json.intMemberOrAbsent;
import static io.floci.aws.services.ses.SesV2Json.putTimestamp;
import static io.floci.aws.services.ses.SesV2Json.readOptionBody;
import static io.floci.aws.services.ses.SesV2Json.stringMemberOrAbsent;

/**
 * SES V2 export jobs ({@code /v2/email/export-jobs}, {@code /v2/email/list-export-jobs}).
 *
 * <p>Probe-confirmed against real SES (2026-09-23): a request that names its own {@code S3Url} is
 * refused before the Virtual Deliverability Manager gate is reached, which is why the gate is
 * passed into the service rather than checked first as it is for message insights and metric data.
 * The gate itself answers {@code BadRequestException} 400 here, where those two answer
 * {@code NotFoundException} 404 with the same sentence.
 */
@Path("/v2/email")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SesExportJobController {

    private final SesExportJobService exportJobService;
    private final SesAccountService accountService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SesExportJobController(SesExportJobService exportJobService,
                                  SesAccountService accountService,
                                  RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.exportJobService = exportJobService;
        this.accountService = accountService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/export-jobs")
    public Response createExportJob(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readOptionBody(objectMapper, body);
        SesV2RequestShapes.check("CreateExportJob", request);
        JsonNode destination = request.path("ExportDestination");
        JsonNode dataSource = request.path("ExportDataSource");
        ExportJob job = exportJobService.createExportJob(region, regionResolver.getAccountId(),
                dataSource, destination,
                () -> accountService.requireVdmEnabled(region, "BadRequestException", 400));
        ObjectNode result = objectMapper.createObjectNode();
        result.put("JobId", job.getJobId());
        return Response.ok(result).build();
    }

    @GET
    @Path("/export-jobs/{jobId}")
    public Response getExportJob(@Context HttpHeaders headers, @PathParam("jobId") String jobId) {
        String region = regionResolver.resolveRegion(headers);
        ExportJob job = exportJobService.getExportJob(region, jobId);
        ObjectNode result = objectMapper.createObjectNode();
        result.put("JobId", job.getJobId());
        result.put("ExportSourceType", job.getExportSourceType());
        result.put("JobStatus", job.getJobStatus());

        ObjectNode destination = result.putObject("ExportDestination");
        destination.put("DataFormat", job.getDataFormat());
        exportJobService.presignedUrl(job).ifPresent(url -> destination.put("S3Url", url));
        result.set("ExportDataSource", readOptionBody(objectMapper, job.getDataSource()));

        putTimestamp(result, "CreatedTimestamp", job.getCreatedTimestamp());
        putTimestamp(result, "CompletedTimestamp", job.getCompletedTimestamp());
        // AWS returns the structure even before a count exists. It never fills
        // ExportedRecordsCount, so Floci leaves that out although the model carries it.
        ObjectNode statistics = result.putObject("Statistics");
        if (job.getProcessedRecordsCount() != null) {
            statistics.put("ProcessedRecordsCount", job.getProcessedRecordsCount());
        }
        if (job.getErrorMessage() != null) {
            result.putObject("FailureInfo").put("ErrorMessage", job.getErrorMessage());
        }
        return Response.ok(result).build();
    }

    @POST
    @Path("/list-export-jobs")
    public Response listExportJobs(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readOptionBody(objectMapper, body);
        String sourceType = stringMemberOrAbsent(request, "ExportSourceType");
        String jobStatus = stringMemberOrAbsent(request, "JobStatus");
        Integer pageSize = intMemberOrAbsent(request, "PageSize");
        String nextToken = stringMemberOrAbsent(request, "NextToken");
        PaginatedResult<ExportJob> page = exportJobService.listExportJobs(region, sourceType, jobStatus,
                SesListPaging.V2_LIST_EXPORT_JOBS, pageSize, nextToken);

        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode jobs = result.putArray("ExportJobs");
        for (ExportJob job : page.items()) {
            ObjectNode node = jobs.addObject();
            node.put("JobId", job.getJobId());
            node.put("ExportSourceType", job.getExportSourceType());
            node.put("JobStatus", job.getJobStatus());
            putTimestamp(node, "CreatedTimestamp", job.getCreatedTimestamp());
            putTimestamp(node, "CompletedTimestamp", job.getCompletedTimestamp());
        }
        result.put("NextToken", page.nextToken());
        return Response.ok(result).build();
    }

    @PUT
    @Path("/export-jobs/{jobId}/cancel")
    public Response cancelExportJob(@Context HttpHeaders headers, @PathParam("jobId") String jobId) {
        String region = regionResolver.resolveRegion(headers);
        exportJobService.cancelExportJob(region, jobId);
        return Response.ok(objectMapper.createObjectNode()).build();
    }
}

package io.floci.aws.services.iot;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iot.model.IotJobTemplate;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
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

/**
 * REST-JSON routes for CreateJobTemplate, DescribeJobTemplate, ListJobTemplates and DeleteJobTemplate.
 * {@link IotDeviceManagementRouteFilter} moves requests signed for IoT under this controller's
 * internal prefix.
 */
@Path(IotDeviceManagementRouteFilter.INTERNAL_PREFIX + "/job-templates")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class IotJobTemplateController {

    private final IotJobTemplateService templateService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public IotJobTemplateController(IotJobTemplateService templateService, RegionResolver regionResolver,
                                    ObjectMapper objectMapper) {
        this.templateService = templateService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @PUT
    @Path("/{jobTemplateId}")
    public Response createJobTemplate(@Context HttpHeaders headers, @PathParam("jobTemplateId") String jobTemplateId,
                                      String body) {
        IotJobTemplate created = templateService.createJobTemplate(jobTemplateId,
                IotRequestBody.read(objectMapper, body), regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()
                .put("jobTemplateArn", created.jobTemplateArn())
                .put("jobTemplateId", created.jobTemplateId())).build();
    }

    @GET
    @Path("/{jobTemplateId}")
    public Response describeJobTemplate(@Context HttpHeaders headers,
                                        @PathParam("jobTemplateId") String jobTemplateId) {
        IotJobTemplate template = templateService.describeJobTemplate(jobTemplateId,
                regionResolver.resolveRegion(headers));
        ObjectNode response = summary(template);
        if (template.document() != null) {
            response.put("document", template.document());
        }
        if (template.documentSource() != null) {
            response.put("documentSource", template.documentSource());
        }
        template.settings().properties().forEach(entry -> response.set(entry.getKey(), entry.getValue()));
        return Response.ok(response).build();
    }

    @GET
    public Response listJobTemplates(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                                     @QueryParam("nextToken") String nextToken) {
        PaginatedResult<IotJobTemplate> page = templateService.listJobTemplates(
                Pagination.parseMaxResults(maxResults, "InvalidRequestException"), nextToken,
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode templates = response.putArray("jobTemplates");
        page.items().forEach(template -> templates.add(summary(template)));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/{jobTemplateId}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteJobTemplate(@Context HttpHeaders headers,
                                      @PathParam("jobTemplateId") String jobTemplateId) {
        templateService.deleteJobTemplate(jobTemplateId, regionResolver.resolveRegion(headers));
        return Response.ok().build();
    }

    private ObjectNode summary(IotJobTemplate template) {
        return objectMapper.createObjectNode()
                .put("jobTemplateArn", template.jobTemplateArn())
                .put("jobTemplateId", template.jobTemplateId())
                .put("description", template.description())
                .put("createdAt", EpochSeconds.fromInstant(template.createdAt()));
    }
}

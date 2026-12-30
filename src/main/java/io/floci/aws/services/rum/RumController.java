package io.floci.aws.services.rum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.rum.model.AppMonitor;
import io.floci.aws.services.rum.model.RumEvent;
import io.floci.aws.services.rum.model.RumMetricDefinition;
import io.floci.aws.services.rum.model.RumMetricsDestination;
import io.floci.aws.services.rum.model.RumResourcePolicy;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * CloudWatch RUM (Smithy restJson1) — minimal app-monitor lifecycle.
 *
 * <p>Exists so the CDK RUM AppMonitor custom resource ({@code Custom::AWS} / AwsCustomResource) —
 * which calls {@code rum:createAppMonitor}/{@code updateAppMonitor}/{@code deleteAppMonitor} — gets a
 * JSON response. Without a {@code rum} service these requests fell through to the S3 catch-all
 * ({@code @Path("/{bucket}")}) and returned an XML error, which the restJson1 SDK could not parse.
 *
 * <p>The literal {@code /appmonitor} paths take JAX-RS precedence over S3's {@code /{bucket}} and
 * {@code /{bucket}/{key}} template routes, so these routes win with no extra routing wiring.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class RumController {

    private final RumService service;
    private final RumDataService data;
    private final RumMetricsService metrics;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;

    @Inject
    public RumController(RumService service, RumDataService data, RumMetricsService metrics,
                         ObjectMapper objectMapper, RegionResolver regionResolver) {
        this.service = service;
        this.data = data;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
    }

    private ObjectNode parse(String body) {
        if (body == null || body.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode request = objectMapper.readTree(body);
            if (request instanceof ObjectNode object) {
                return object;
            }
            throw new AwsException("ValidationException", "Request body must be a JSON object.", 400);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("ValidationException", "Request body is not valid JSON.", 400);
        }
    }

    @POST
    @Path("/appmonitor")
    public Response createAppMonitor(@Context HttpHeaders headers, String body) {
        JsonNode request = parse(body);
        AppMonitor monitor = service.createAppMonitor(regionResolver.resolveRegion(headers), request);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Id", monitor.getId());
        return Response.ok(response).build();
    }

    @GET
    @Path("/appmonitor/{name}")
    public Response getAppMonitor(@Context HttpHeaders headers, @PathParam("name") String name) {
        AppMonitor monitor = service.getAppMonitor(regionResolver.resolveRegion(headers), name);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("AppMonitor", objectMapper.valueToTree(monitor));
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/appmonitor/{name}")
    public Response updateAppMonitor(
            @Context HttpHeaders headers, @PathParam("name") String name, String body) {
        JsonNode request = parse(body);
        service.updateAppMonitor(regionResolver.resolveRegion(headers), name, request);
        return Response.ok().build();
    }

    @DELETE
    @Path("/appmonitor/{name}")
    public Response deleteAppMonitor(@Context HttpHeaders headers, @PathParam("name") String name) {
        data.deleteAppMonitor(regionResolver.resolveRegion(headers), name);
        return Response.ok().build();
    }

    @POST
    @Path("/appmonitors")
    @Consumes(MediaType.WILDCARD)
    public Response listAppMonitors(
            @Context HttpHeaders headers,
            @QueryParam("maxResults") String maxResults,
            @QueryParam("nextToken") String nextToken) {
        RumService.Page page = service.listAppMonitors(
                regionResolver.resolveRegion(headers), maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("AppMonitorSummaries");
        for (AppMonitor monitor : page.monitors()) {
            ObjectNode summary = objectMapper.createObjectNode();
            summary.put("Created", monitor.getCreated());
            summary.put("Id", monitor.getId());
            summary.put("LastModified", monitor.getLastModified());
            summary.put("Name", monitor.getName());
            summary.put("Platform", monitor.getPlatform());
            summary.put("State", monitor.getState());
            summaries.add(summary);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/appmonitors/{Id}")
    public Response putRumEvents(@Context HttpHeaders headers, @PathParam("Id") String id, String body) {
        data.putRumEvents(regionResolver.resolveRegion(headers), id, parse(body));
        return Response.ok().build();
    }

    @POST
    @Path("/appmonitor/{Name}/data")
    public Response getAppMonitorData(@Context HttpHeaders headers, @PathParam("Name") String name, String body) {
        PaginatedResult<RumEvent> page = data.getAppMonitorData(regionResolver.resolveRegion(headers), name,
                parse(body));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode events = response.putArray("Events");
        page.items().forEach(event -> events.add(event.event().toString()));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @PUT
    @Path("/appmonitor/{Name}/policy")
    public Response putResourcePolicy(@Context HttpHeaders headers, @PathParam("Name") String name, String body) {
        return policy(data.putResourcePolicy(regionResolver.resolveRegion(headers), name, parse(body)));
    }

    @GET
    @Path("/appmonitor/{Name}/policy")
    public Response getResourcePolicy(@Context HttpHeaders headers, @PathParam("Name") String name) {
        return policy(data.getResourcePolicy(regionResolver.resolveRegion(headers), name));
    }

    @DELETE
    @Path("/appmonitor/{Name}/policy")
    public Response deleteResourcePolicy(@Context HttpHeaders headers, @PathParam("Name") String name,
                                         @QueryParam("policyRevisionId") String policyRevisionId) {
        RumResourcePolicy deleted = data.deleteResourcePolicy(regionResolver.resolveRegion(headers), name,
                policyRevisionId);
        ObjectNode response = objectMapper.createObjectNode();
        if (deleted.revisionId() != null) {
            response.put("PolicyRevisionId", deleted.revisionId());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/rummetrics/{AppMonitorName}/metricsdestination")
    public Response putRumMetricsDestination(@Context HttpHeaders headers, @PathParam("AppMonitorName") String name,
                                             String body) {
        metrics.putDestination(regionResolver.resolveRegion(headers), name, parse(body));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @GET
    @Path("/rummetrics/{AppMonitorName}/metricsdestination")
    public Response listRumMetricsDestinations(@Context HttpHeaders headers, @PathParam("AppMonitorName") String name,
                                               @QueryParam("maxResults") String maxResults,
                                               @QueryParam("nextToken") String nextToken) {
        PaginatedResult<RumMetricsDestination> page = metrics.listDestinations(regionResolver.resolveRegion(headers),
                name, query(null, null, maxResults, nextToken));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode destinations = response.putArray("Destinations");
        for (RumMetricsDestination destination : page.items()) {
            ObjectNode summary = destinations.addObject().put("Destination", destination.destination());
            putGiven(summary, "DestinationArn", destination.arn());
            putGiven(summary, "IamRoleArn", destination.iamRoleArn());
        }
        putGiven(response, "NextToken", page.nextToken());
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/rummetrics/{AppMonitorName}/metricsdestination")
    public Response deleteRumMetricsDestination(@Context HttpHeaders headers,
                                                @PathParam("AppMonitorName") String name,
                                                @QueryParam("destination") String destination,
                                                @QueryParam("destinationArn") String destinationArn) {
        metrics.deleteDestination(regionResolver.resolveRegion(headers), name,
                query(destination, destinationArn, null, null));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/rummetrics/{AppMonitorName}/metrics")
    public Response batchCreateRumMetricDefinitions(@Context HttpHeaders headers,
                                                    @PathParam("AppMonitorName") String name, String body) {
        RumMetricsService.BatchResult result = metrics.createDefinitions(regionResolver.resolveRegion(headers), name,
                parse(body));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Errors", errors(result, "MetricDefinition"));
        response.set("MetricDefinitions", definitions(result.definitions()));
        return Response.ok(response).build();
    }

    @GET
    @Path("/rummetrics/{AppMonitorName}/metrics")
    public Response batchGetRumMetricDefinitions(@Context HttpHeaders headers,
                                                 @PathParam("AppMonitorName") String name,
                                                 @QueryParam("destination") String destination,
                                                 @QueryParam("destinationArn") String destinationArn,
                                                 @QueryParam("maxResults") String maxResults,
                                                 @QueryParam("nextToken") String nextToken) {
        PaginatedResult<RumMetricDefinition> page = metrics.getDefinitions(regionResolver.resolveRegion(headers), name,
                query(destination, destinationArn, maxResults, nextToken));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("MetricDefinitions", definitions(page.items()));
        putGiven(response, "NextToken", page.nextToken());
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/rummetrics/{AppMonitorName}/metrics")
    public Response updateRumMetricDefinition(@Context HttpHeaders headers, @PathParam("AppMonitorName") String name,
                                              String body) {
        metrics.updateDefinition(regionResolver.resolveRegion(headers), name, parse(body));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @DELETE
    @Path("/rummetrics/{AppMonitorName}/metrics")
    public Response batchDeleteRumMetricDefinitions(@Context HttpHeaders headers,
                                                    @PathParam("AppMonitorName") String name,
                                                    @QueryParam("destination") String destination,
                                                    @QueryParam("destinationArn") String destinationArn,
                                                    @QueryParam("metricDefinitionIds") List<String> ids) {
        ObjectNode request = query(destination, destinationArn, null, null);
        if (!ids.isEmpty()) {
            ids.forEach(request.putArray("MetricDefinitionIds")::add);
        }
        RumMetricsService.BatchResult result = metrics.deleteDefinitions(regionResolver.resolveRegion(headers), name,
                request);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Errors", errors(result, "MetricDefinitionId"));
        ArrayNode deleted = response.putArray("MetricDefinitionIds");
        result.definitions().forEach(definition -> deleted.add(definition.id()));
        return Response.ok(response).build();
    }

    /** The members a request on a metrics destination gives in its query string, as a body would hold them. */
    private ObjectNode query(String destination, String destinationArn, String maxResults, String nextToken) {
        ObjectNode request = objectMapper.createObjectNode();
        putGiven(request, "Destination", destination);
        putGiven(request, "DestinationArn", destinationArn);
        putGiven(request, "NextToken", nextToken);
        Integer max = Pagination.parseMaxResults(maxResults, "ValidationException");
        if (max != null) {
            request.put("MaxResults", max);
        }
        return request;
    }

    private ArrayNode definitions(List<RumMetricDefinition> definitions) {
        ArrayNode array = objectMapper.createArrayNode();
        for (RumMetricDefinition definition : definitions) {
            array.addObject().put("MetricDefinitionId", definition.id())
                    .setAll((ObjectNode) definition.definition().deepCopy());
        }
        return array;
    }

    private ArrayNode errors(RumMetricsService.BatchResult result, String member) {
        ArrayNode errors = objectMapper.createArrayNode();
        for (RumMetricsService.Failure failure : result.failures()) {
            ObjectNode error = errors.addObject();
            error.set(member, failure.item());
            error.put("ErrorCode", failure.code()).put("ErrorMessage", failure.message());
        }
        return errors;
    }

    private static void putGiven(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }

    private Response policy(RumResourcePolicy policy) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("PolicyDocument", policy.document());
        if (policy.revisionId() != null) {
            response.put("PolicyRevisionId", policy.revisionId());
        }
        return Response.ok(response).build();
    }
}

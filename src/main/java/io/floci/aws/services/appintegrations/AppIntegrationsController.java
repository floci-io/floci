package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appintegrations.model.DataIntegration;
import io.floci.aws.services.appintegrations.model.DataIntegrationAssociation;
import io.floci.aws.services.appintegrations.model.EventIntegration;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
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

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Amazon AppIntegrations REST-JSON controller (API version 2020-07-29).
 *
 * <p>Tag operations live on the shared {@code /tags/{resourceArn}} path and are served by
 * {@code SharedTagsController} through {@link AppIntegrationsService}'s {@code TagHandler}.
 * Only the operations declared below are served; anything else falls through to the
 * emulator's not-found handling rather than a stub success.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AppIntegrationsController {

    private final AppIntegrationsService appIntegrationsService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AppIntegrationsController(AppIntegrationsService appIntegrationsService,
                                     RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.appIntegrationsService = appIntegrationsService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/eventIntegrations")
    public Response createEventIntegration(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        EventIntegration integration = appIntegrationsService.createEventIntegration(
                textOrNull(request, "Name"),
                textOrNull(request, "Description"),
                request.get("EventFilter"),
                textOrNull(request, "EventBridgeBus"),
                parseTags(request.get("Tags")),
                region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("EventIntegrationArn", integration.getEventIntegrationArn());
        return Response.ok(response).build();
    }

    @GET
    @Path("/eventIntegrations/{name}")
    public Response getEventIntegration(@PathParam("name") String name, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        EventIntegration integration = appIntegrationsService.getEventIntegration(name, region);
        return Response.ok(eventIntegrationNode(integration)).build();
    }

    @PATCH
    @Path("/eventIntegrations/{name}")
    public Response updateEventIntegration(@PathParam("name") String name,
                                           @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        appIntegrationsService.updateEventIntegration(name, optionalText(request, "Description"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @DELETE
    @Path("/eventIntegrations/{name}")
    public Response deleteEventIntegration(@PathParam("name") String name, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        appIntegrationsService.deleteEventIntegration(name, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @GET
    @Path("/eventIntegrations")
    public Response listEventIntegrations(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode integrations = response.putArray("EventIntegrations");
        for (EventIntegration integration : appIntegrationsService.listEventIntegrations(region)) {
            integrations.add(eventIntegrationNode(integration));
        }
        return Response.ok(response).build();
    }

    /**
     * Associations are created by the consuming service (Amazon Connect and friends)
     * when it binds a client to the integration. Floci has no path that creates one, so
     * an existing integration always reports an empty list; a missing one still raises
     * ResourceNotFoundException.
     */
    @GET
    @Path("/eventIntegrations/{name}/associations")
    public Response listEventIntegrationAssociations(@PathParam("name") String name,
                                                     @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        appIntegrationsService.getEventIntegration(name, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("EventIntegrationAssociations");
        return Response.ok(response).build();
    }

    @POST
    @Path("/dataIntegrations")
    public Response createDataIntegration(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        DataIntegration integration = appIntegrationsService.createDataIntegration(
                textOrNull(request, "Name"),
                textOrNull(request, "Description"),
                textOrNull(request, "KmsKey"),
                textOrNull(request, "SourceURI"),
                request.get("ScheduleConfig"),
                request.get("FileConfiguration"),
                request.get("ObjectConfiguration"),
                parseTags(request.get("Tags")),
                region);

        ObjectNode response = dataIntegrationNode(integration);
        String clientToken = textOrNull(request, "ClientToken");
        if (clientToken != null) {
            response.put("ClientToken", clientToken);
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/dataIntegrations/{identifier}")
    public Response getDataIntegration(@PathParam("identifier") String identifier,
                                       @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        DataIntegration integration = appIntegrationsService.getDataIntegration(identifier, region);
        return Response.ok(dataIntegrationNode(integration)).build();
    }

    @PATCH
    @Path("/dataIntegrations/{identifier}")
    public Response updateDataIntegration(@PathParam("identifier") String identifier,
                                          @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        appIntegrationsService.updateDataIntegration(identifier, optionalText(request, "Name"),
                optionalText(request, "Description"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @DELETE
    @Path("/dataIntegrations/{identifier}")
    public Response deleteDataIntegration(@PathParam("identifier") String identifier,
                                          @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        appIntegrationsService.deleteDataIntegration(identifier, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @GET
    @Path("/dataIntegrations")
    public Response listDataIntegrations(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode integrations = response.putArray("DataIntegrations");
        for (DataIntegration integration : appIntegrationsService.listDataIntegrations(region)) {
            ObjectNode summary = integrations.addObject();
            summary.put("Arn", integration.getArn());
            summary.put("Name", integration.getName());
            if (integration.getSourceUri() != null) {
                summary.put("SourceURI", integration.getSourceUri());
            }
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/dataIntegrations/{Identifier}/associations")
    public Response createDataIntegrationAssociation(@PathParam("Identifier") String identifier,
                                                     @Context HttpHeaders headers, String body) {
        DataIntegrationAssociation association = appIntegrationsService.createDataIntegrationAssociation(identifier,
                AppIntegrationsRequests.body(objectMapper, body), regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("DataIntegrationAssociationId", association.getId());
        response.put("DataIntegrationArn", association.getDataIntegrationArn());
        return Response.ok(response).build();
    }

    /** No {@code LastExecutionStatus}: Floci runs no job for an association. */
    @GET
    @Path("/dataIntegrations/{Identifier}/associations")
    public Response listDataIntegrationAssociations(@PathParam("Identifier") String identifier,
                                                    @Context HttpHeaders headers,
                                                    @QueryParam("nextToken") String nextToken,
                                                    @QueryParam("maxResults") String maxResults) {
        PaginatedResult<DataIntegrationAssociation> page = appIntegrationsService.listDataIntegrationAssociations(
                identifier, AppIntegrationsRequests.page(objectMapper, nextToken, maxResults),
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode associations = response.putArray("DataIntegrationAssociations");
        for (DataIntegrationAssociation association : page.items()) {
            ObjectNode summary = associations.addObject();
            summary.put("DataIntegrationAssociationArn", association.getArn());
            summary.put("DataIntegrationArn", association.getDataIntegrationArn());
            if (association.getClientId() != null) {
                summary.put("ClientId", association.getClientId());
            }
            if (association.getDestinationUri() != null) {
                summary.put("DestinationURI", association.getDestinationUri());
            }
            setIfPresent(summary, "ExecutionConfiguration", association.getExecutionConfiguration());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/dataIntegrations/{Identifier}/associations/{DataIntegrationAssociationIdentifier}")
    public Response updateDataIntegrationAssociation(
            @PathParam("Identifier") String identifier,
            @PathParam("DataIntegrationAssociationIdentifier") String associationId,
            @Context HttpHeaders headers, String body) {
        appIntegrationsService.updateDataIntegrationAssociation(identifier, associationId,
                AppIntegrationsRequests.body(objectMapper, body), regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode eventIntegrationNode(EventIntegration integration) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", integration.getName());
        if (integration.getDescription() != null) {
            node.put("Description", integration.getDescription());
        }
        node.put("EventIntegrationArn", integration.getEventIntegrationArn());
        node.put("EventBridgeBus", integration.getEventBridgeBus());
        node.putObject("EventFilter").put("Source", integration.getEventFilterSource());
        node.set("Tags", objectMapper.valueToTree(
                integration.getTags() != null ? integration.getTags() : Map.of()));
        return node;
    }

    private ObjectNode dataIntegrationNode(DataIntegration integration) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Arn", integration.getArn());
        node.put("Id", integration.getId());
        node.put("Name", integration.getName());
        if (integration.getDescription() != null) {
            node.put("Description", integration.getDescription());
        }
        node.put("KmsKey", integration.getKmsKey());
        if (integration.getSourceUri() != null) {
            node.put("SourceURI", integration.getSourceUri());
        }
        setIfPresent(node, "ScheduleConfiguration", integration.getScheduleConfiguration());
        setIfPresent(node, "FileConfiguration", integration.getFileConfiguration());
        setIfPresent(node, "ObjectConfiguration", integration.getObjectConfiguration());
        node.set("Tags", objectMapper.valueToTree(
                integration.getTags() != null ? integration.getTags() : Map.of()));
        return node;
    }

    private void setIfPresent(ObjectNode node, String field, JsonNode value) {
        if (value != null && !value.isNull()) {
            node.set(field, value);
        }
    }

    private JsonNode readTree(String body) {
        return AppIntegrationsRequests.body(objectMapper, body);
    }

    private String textOrNull(JsonNode node, String field) {
        return optionalText(node, field).orElse(null);
    }

    private Optional<String> optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return Optional.empty();
        }
        return Optional.of(JsonNodes.asText(value));
    }

    private Map<String, String> parseTags(JsonNode tagsNode) {
        Map<String, String> tags = new HashMap<>();
        if (tagsNode != null && tagsNode.isObject()) {
            tagsNode.properties().iterator().forEachRemaining(e -> tags.put(e.getKey(), JsonNodes.asText(e.getValue())));
        }
        return tags;
    }
}

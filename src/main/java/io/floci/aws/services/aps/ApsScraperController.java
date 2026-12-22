package io.floci.aws.services.aps;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.model.RequestReceipt;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.aps.model.ScraperLoggingConfiguration;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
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
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.BinaryNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AMP's scrapers (Smithy restJson1, SigV4 scope {@code aps}): create, describe, list, update and delete a scraper, its
 * logging configuration, and the default scrape configuration. Tags go through the shared {@code /tags/{resourceArn}}
 * dispatcher to {@link ApsService}, as a workspace's do. Every request is checked against the model's constraints
 * before {@link ApsScraperService} takes it.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ApsScraperController {

    /** ListScrapers' own query members; every other query member is one of its {@code filters}. */
    private static final List<String> LIST_MEMBERS = List.of("nextToken", "maxResults");

    private final ApsScraperService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public ApsScraperController(ApsScraperService service, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/scrapers")
    public Response createScraper(@Context HttpHeaders headers, Map<String, Object> request) {
        ObjectNode checked = checked("CreateScraper", null, request);
        Scraper scraper = service.createScraper(regionResolver.resolveRegion(headers), checked);
        return Response.status(202).entity(mutation(scraper, true)).build();
    }

    @GET
    @Path("/scrapers")
    public Response listScrapers(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                 @QueryParam("nextToken") String nextToken,
                                 @QueryParam("maxResults") String maxResults) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        uriInfo.getQueryParameters().forEach((key, values) -> {
            if (!LIST_MEMBERS.contains(key)) {
                filters.put(key, List.copyOf(values));
            }
        });
        Map<String, Object> members = new LinkedHashMap<>();
        if (!filters.isEmpty()) {
            members.put("filters", filters);
        }
        if (nextToken != null) {
            members.put("nextToken", nextToken);
        }
        Integer pageSize = Pagination.parseMaxResults(maxResults, "ValidationException");
        if (pageSize != null) {
            members.put("maxResults", pageSize);
        }
        checked("ListScrapers", null, members);
        PaginatedResult<Scraper> page = service.listScrapers(regionResolver.resolveRegion(headers), filters,
                pageSize, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("scrapers", objectMapper.valueToTree(page.items().stream()
                .map(scraper -> description(scraper, false)).toList()));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/scrapers/{scraperId}")
    public Response describeScraper(@Context HttpHeaders headers, @PathParam("scraperId") String scraperId) {
        checked("DescribeScraper", scraperId, null);
        Scraper scraper = service.describeScraper(regionResolver.resolveRegion(headers), scraperId);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("scraper", description(scraper, true));
        return Response.ok(response).build();
    }

    @PUT
    @Path("/scrapers/{scraperId}")
    public Response updateScraper(@Context HttpHeaders headers, @PathParam("scraperId") String scraperId,
                                  Map<String, Object> request) {
        ObjectNode checked = checked("UpdateScraper", scraperId, request);
        checked.remove("scraperId");
        Scraper scraper = service.updateScraper(regionResolver.resolveRegion(headers), scraperId, checked);
        return Response.status(202).entity(mutation(scraper, true)).build();
    }

    @DELETE
    @Path("/scrapers/{scraperId}")
    public Response deleteScraper(@Context HttpHeaders headers, @PathParam("scraperId") String scraperId,
                                  @QueryParam("clientToken") String clientToken) {
        checked("DeleteScraper", scraperId, clientToken == null ? null : Map.of("clientToken", clientToken));
        Scraper scraper = service.deleteScraper(regionResolver.resolveRegion(headers), scraperId, clientToken);
        return Response.status(202).entity(mutation(scraper, false)).build();
    }

    @GET
    @Path("/scraperconfiguration")
    public Response getDefaultScraperConfiguration() {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("configuration", Base64.getEncoder().encodeToString(service.defaultScraperConfiguration()));
        return Response.ok(response).build();
    }

    @GET
    @Path("/scrapers/{scraperId}/logging-configuration")
    public Response describeScraperLoggingConfiguration(@Context HttpHeaders headers,
                                                        @PathParam("scraperId") String scraperId) {
        checked("DescribeScraperLoggingConfiguration", scraperId, null);
        ScraperLoggingConfiguration configuration = service.describeScraperLoggingConfiguration(
                regionResolver.resolveRegion(headers), scraperId);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("status", status(configuration.getStatus(), configuration.getStatusReason()));
        response.put("scraperId", configuration.getScraperId());
        response.set("loggingDestination", loggingDestination(configuration.getLogGroupArn()));
        response.set("scraperComponents", objectMapper.readTree(configuration.getScraperComponents()));
        response.put("modifiedAt", EpochSeconds.fromInstant(configuration.getModifiedAt()));
        return Response.ok(response).build();
    }

    @PUT
    @Path("/scrapers/{scraperId}/logging-configuration")
    public Response updateScraperLoggingConfiguration(@Context HttpHeaders headers,
                                                      @PathParam("scraperId") String scraperId,
                                                      Map<String, Object> request) {
        ObjectNode checked = checked("UpdateScraperLoggingConfiguration", scraperId, request);
        RequestReceipt answer = service.updateScraperLoggingConfiguration(regionResolver.resolveRegion(headers),
                scraperId, checked.path("loggingDestination").path("cloudWatchLogs").path("logGroupArn").asString(),
                checked.get("scraperComponents"), textOrNull(checked, "clientToken"));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("status", status(answer.getStatus(), answer.getStatusReason()));
        return Response.status(202).entity(response).build();
    }

    @DELETE
    @Path("/scrapers/{scraperId}/logging-configuration")
    public Response deleteScraperLoggingConfiguration(@Context HttpHeaders headers,
                                                      @PathParam("scraperId") String scraperId,
                                                      @QueryParam("clientToken") String clientToken) {
        checked("DeleteScraperLoggingConfiguration", scraperId,
                clientToken == null ? null : Map.of("clientToken", clientToken));
        service.deleteScraperLoggingConfiguration(regionResolver.resolveRegion(headers), scraperId, clientToken);
        return Response.status(202).build();
    }

    // ── Helpers ──

    /**
     * The members of {@code operation}'s request, the body's or query string's {@code members} with the scraper ID of
     * its path, once they meet the model's constraints.
     */
    private ObjectNode checked(String operation, String scraperId, Map<String, Object> members) {
        ObjectNode request = members == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(members);
        if (scraperId != null) {
            request.put("scraperId", scraperId);
        }
        ApsRequestShapes.check(operation, withBlobDecoded(request));
        return request;
    }

    /**
     * {@code request} as the check reads it: REST JSON carries the configuration blob as base64 text, and the check
     * takes a blob as its bytes. Text that is not base64 stays text, which the check refuses as no blob.
     */
    private static JsonNode withBlobDecoded(ObjectNode request) {
        if (!(request.get("scrapeConfiguration") instanceof ObjectNode configuration)
                || !configuration.path("configurationBlob").isString()) {
            return request;
        }
        byte[] blob;
        try {
            blob = Base64.getDecoder().decode(configuration.get("configurationBlob").stringValue(null));
        } catch (IllegalArgumentException notBase64) {
            return request;
        }
        ObjectNode decoded = request.deepCopy();
        ((ObjectNode) decoded.get("scrapeConfiguration")).set("configurationBlob", BinaryNode.valueOf(blob));
        return decoded;
    }

    /** What CreateScraper, UpdateScraper and DeleteScraper answer: the scraper's ID and status, with its ARN and tags. */
    private ObjectNode mutation(Scraper scraper, boolean withArn) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("scraperId", scraper.getScraperId());
        if (withArn) {
            response.put("arn", scraper.getArn());
        }
        response.set("status", status(scraper.getStatus(), null));
        if (withArn && scraper.getTags() != null) {
            response.set("tags", objectMapper.valueToTree(scraper.getTags()));
        }
        return response;
    }

    /** A ScraperDescription, or with {@code withConfiguration} false a ScraperSummary, which has no configuration. */
    private ObjectNode description(Scraper scraper, boolean withConfiguration) {
        ObjectNode node = objectMapper.createObjectNode();
        if (scraper.getAlias() != null) {
            node.put("alias", scraper.getAlias());
        }
        node.put("scraperId", scraper.getScraperId());
        node.put("arn", scraper.getArn());
        node.put("roleArn", scraper.getRoleArn());
        node.set("status", status(scraper.getStatus(), null));
        node.put("createdAt", EpochSeconds.fromInstant(scraper.getCreatedAt()));
        node.put("lastModifiedAt", EpochSeconds.fromInstant(scraper.getLastModifiedAt()));
        node.set("tags", objectMapper.valueToTree(scraper.getTags() == null ? Map.of() : scraper.getTags()));
        if (scraper.getStatusReason() != null) {
            node.put("statusReason", scraper.getStatusReason());
        }
        if (withConfiguration) {
            ObjectNode configuration = objectMapper.createObjectNode();
            configuration.put("configurationBlob", scraper.getConfigurationBlob());
            node.set("scrapeConfiguration", configuration);
        }
        node.set("source", objectMapper.readTree(scraper.getSource()));
        node.set("destination", objectMapper.readTree(scraper.getDestination()));
        if (scraper.getRoleConfiguration() != null) {
            node.set("roleConfiguration", objectMapper.readTree(scraper.getRoleConfiguration()));
        }
        if (scraper.getExporters() != null) {
            node.set("exporters", objectMapper.readTree(scraper.getExporters()));
        }
        return node;
    }

    private ObjectNode loggingDestination(String logGroupArn) {
        ObjectNode destination = objectMapper.createObjectNode();
        destination.putObject("cloudWatchLogs").put("logGroupArn", logGroupArn);
        return destination;
    }

    private ObjectNode status(String statusCode, String statusReason) {
        ObjectNode status = objectMapper.createObjectNode();
        status.put("statusCode", statusCode);
        if (statusReason != null) {
            status.put("statusReason", statusReason);
        }
        return status;
    }

    private static String textOrNull(JsonNode request, String member) {
        JsonNode value = request.get(member);
        return value == null || value.isNull() ? null : value.asString();
    }
}

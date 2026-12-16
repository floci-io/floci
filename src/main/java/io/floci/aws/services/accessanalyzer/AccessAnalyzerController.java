package io.floci.aws.services.accessanalyzer;

import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.accessanalyzer.model.Analyzer;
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
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AccessAnalyzerController {
    private final AccessAnalyzerService accessAnalyzerService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final PolicyValidationService policyValidationService;

    @Inject
    public AccessAnalyzerController(AccessAnalyzerService accessAnalyzerService,
                                    RegionResolver regionResolver, ObjectMapper objectMapper,
                                    PolicyValidationService policyValidationService) {
        this.accessAnalyzerService = accessAnalyzerService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.policyValidationService = policyValidationService;
    }

    @POST
    @Path("/policy/validation")
    public Response validatePolicy(String body, @QueryParam("maxResults") String maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        return Response.ok(policyValidationService.validate(readTree(body),
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken)).build();
    }

    @GET
    @Path("/analyzer")
    public Response listAnalyzers(@Context HttpHeaders headers,
                                  @QueryParam("type") String type,
                                  @QueryParam("maxResults") String maxResults,
                                  @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<Analyzer> page = accessAnalyzerService.listAnalyzers(
                region, type, Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("analyzers");
        page.items().forEach(analyzer -> items.add(analyzerSummary(analyzer)));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @PUT
    @Path("/analyzer")
    public Response createAnalyzer(@Context HttpHeaders headers, String body) {
        Analyzer analyzer = accessAnalyzerService.createAnalyzer(readTree(body), regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("arn", analyzer.getArn());
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/analyzer/{analyzerName}")
    public Response deleteAnalyzer(@Context HttpHeaders headers, @PathParam("analyzerName") String analyzerName) {
        accessAnalyzerService.deleteAnalyzer(regionResolver.resolveRegion(headers), analyzerName);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @GET
    @Path("/analyzer/{analyzerName}")
    public Response getAnalyzer(@Context HttpHeaders headers, @PathParam("analyzerName") String analyzerName) {
        String region = regionResolver.resolveRegion(headers);
        Analyzer analyzer = accessAnalyzerService.getAnalyzer(region, analyzerName);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("analyzer", analyzerSummary(analyzer));
        return Response.ok(response).build();
    }

    private ObjectNode analyzerSummary(Analyzer analyzer) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("arn", analyzer.getArn());
        node.put("name", analyzer.getName());
        node.put("type", analyzer.getType());
        node.put("status", analyzer.getStatus());
        node.put("createdAt", analyzer.getCreatedAt());
        if (analyzer.getConfiguration() != null) {
            node.set("configuration", analyzer.getConfiguration());
        }
        node.set("tags", objectMapper.valueToTree(analyzer.getTags()));
        return node;
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}

package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.apigateway.ApiGatewayService.StoredMapping;
import io.floci.aws.services.apigateway.model.Account;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.ApiKey;
import io.floci.aws.services.apigateway.model.BasePathMapping;
import io.floci.aws.services.apigateway.model.ClientCertificate;
import io.floci.aws.services.apigateway.model.CustomDomain;
import io.floci.aws.services.apigateway.model.DocumentationPart;
import io.floci.aws.services.apigateway.model.DocumentationVersion;
import io.floci.aws.services.apigateway.model.DomainNameAccessAssociation;
import io.floci.aws.services.apigateway.model.EndpointConfiguration;
import io.floci.aws.services.apigateway.model.EndpointType;
import io.floci.aws.services.apigateway.model.GatewayResponse;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodResponse;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.RequestValidator;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.RoutingRule;
import io.floci.aws.services.apigateway.model.UsagePlan;
import io.floci.aws.services.apigateway.model.UsagePlanKey;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2JsonHandler;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2OpenApiImporter;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Deployment;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.IntegrationResponse;
import io.floci.aws.services.apigatewayv2.model.Model;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.RouteResponse;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.apigatewayv2.model.VpcLink;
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
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.core.io.JsonStringEncoder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Unified AWS API Gateway management endpoints (v1 REST and v2 HTTP).
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes({MediaType.APPLICATION_JSON, "application/json-patch+json"})
public class ApiGatewayController {

    private final ApiGatewayService service;
    private final ApiGatewayV2Service v2Service;
    private final ApiGatewayV2OpenApiImporter v2OpenApiImporter;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final RestLambdaAuthorizer restLambdaAuthorizer;
    private final ApiGatewayClientCertificateService clientCertificates;

    @Inject
    public ApiGatewayController(ApiGatewayService service, ApiGatewayV2Service v2Service,
                                ApiGatewayV2OpenApiImporter v2OpenApiImporter,
                                RegionResolver regionResolver, ObjectMapper objectMapper,
                                RestLambdaAuthorizer restLambdaAuthorizer,
                                ApiGatewayClientCertificateService clientCertificates) {
        this.service = service;
        this.v2Service = v2Service;
        this.v2OpenApiImporter = v2OpenApiImporter;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.restLambdaAuthorizer = restLambdaAuthorizer;
        this.clientCertificates = clientCertificates;
    }

    @DELETE
    @Path("restapis/{apiId}/stages/{stageName}/cache/data")
    public Response flushStageCache(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                    @PathParam("stageName") String stageName) {
        service.flushStageCache(regionResolver.resolveRegion(headers), apiId, stageName);
        return Response.accepted().build();
    }

    @DELETE
    @Path("restapis/{apiId}/stages/{stageName}/cache/authorizers")
    public Response flushStageAuthorizersCache(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                               @PathParam("stageName") String stageName) {
        String region = regionResolver.resolveRegion(headers);
        service.getStage(region, apiId, stageName);
        restLambdaAuthorizer.flush(new StageScope(regionResolver.getAccountId(), region, apiId, stageName));
        return Response.accepted().build();
    }

    private static final TypeReference<List<Map<String, String>>> PATCH_OPERATIONS =
            new TypeReference<>() { };
    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() { };

    /**
     * Reads the {@code patchOperations} envelope shared by every PATCH operation. A body that is not
     * JSON, an envelope that is not an array of string-valued operations, and a structured operation
     * value are all client errors; AWS answers BadRequestException for each.
     *
     * <p>The {@code op} value is checked here too. Handlers each decide which operations they
     * implement, and several skip anything they do not recognise — so without a boundary check an
     * unmodelled {@code op} was answered 200 with the resource silently untouched.
     */
    private List<Map<String, String>> parsePatchOperations(String body, String inputName) {
        List<Map<String, String>> patchOperations;
        try {
            patchOperations =
                    objectMapper.convertValue(objectMapper.readTree(body).path("patchOperations"), PATCH_OPERATIONS);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new AwsException("BadRequestException", "Invalid patchOperations: " + e.getMessage(), 400);
        }
        requirePatchOpsInEnum(patchOperations, inputName);
        return patchOperations;
    }

    private void requirePatchOpsInEnum(List<Map<String, String>> patchOperations, String inputName) {
        if (patchOperations == null) {
            return;
        }
        if (patchOperations.contains(null)) {
            throw new AwsException("BadRequestException", "Invalid patch operation", 400);
        }
        List<String> violations = UsagePlanLimits.opViolations(objectMapper.valueToTree(patchOperations), inputName);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    // ──────────────────────────── Specific v1 Paths (ORDER MATTERS) ────────────────────────────

    @GET
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/responses/{statusCode}")
    public Response getMethodResponse(@Context HttpHeaders headers,
                                      @PathParam("apiId") String apiId,
                                      @PathParam("resourceId") String resourceId,
                                      @PathParam("httpMethod") String httpMethod,
                                      @PathParam("statusCode") String statusCode) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toMethodResponseNode(service.getMethodResponse(region, apiId, resourceId, httpMethod, statusCode)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PUT
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/responses/{statusCode}")
    public Response putMethodResponse(@Context HttpHeaders headers,
                                      @PathParam("apiId") String apiId,
                                      @PathParam("resourceId") String resourceId,
                                      @PathParam("httpMethod") String httpMethod,
                                      @PathParam("statusCode") String statusCode,
                                      String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            MethodResponse resp = service.putMethodResponse(region, apiId, resourceId, httpMethod, statusCode, request);
            return Response.status(201).entity(toMethodResponseNode(resp).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @PATCH
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/responses/{statusCode}")
    public Response updateMethodResponse(@Context HttpHeaders headers,
                                         @PathParam("apiId") String apiId,
                                         @PathParam("resourceId") String resourceId,
                                         @PathParam("httpMethod") String httpMethod,
                                         @PathParam("statusCode") String statusCode,
                                         String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateMethodResponseInput");
        MethodResponse response = service.updateMethodResponse(
                region, apiId, resourceId, httpMethod, statusCode, patchOperations);
        return Response.status(201).entity(toMethodResponseNode(response).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/responses/{statusCode}")
    public Response deleteMethodResponse(@Context HttpHeaders headers,
                                         @PathParam("apiId") String apiId,
                                         @PathParam("resourceId") String resourceId,
                                         @PathParam("httpMethod") String httpMethod,
                                         @PathParam("statusCode") String statusCode) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteMethodResponse(region, apiId, resourceId, httpMethod, statusCode);
        return Response.noContent().build();
    }

    @GET
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration/responses/{statusCode}")
    public Response getIntegrationResponse(@Context HttpHeaders headers,
                                           @PathParam("apiId") String apiId,
                                           @PathParam("resourceId") String resourceId,
                                           @PathParam("httpMethod") String httpMethod,
                                           @PathParam("statusCode") String statusCode) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toIntegrationResponseNode(service.getIntegrationResponse(region, apiId, resourceId, httpMethod, statusCode)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PUT
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration/responses/{statusCode}")
    public Response putIntegrationResponse(@Context HttpHeaders headers,
                                           @PathParam("apiId") String apiId,
                                           @PathParam("resourceId") String resourceId,
                                           @PathParam("httpMethod") String httpMethod,
                                           @PathParam("statusCode") String statusCode,
                                           String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            io.floci.aws.services.apigateway.model.IntegrationResponse ir = service.putIntegrationResponse(region, apiId, resourceId, httpMethod, statusCode, request);
            return Response.status(201).entity(toIntegrationResponseNode(ir).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration/responses/{statusCode}")
    public Response deleteIntegrationResponse(@Context HttpHeaders headers,
                                              @PathParam("apiId") String apiId,
                                              @PathParam("resourceId") String resourceId,
                                              @PathParam("httpMethod") String httpMethod,
                                              @PathParam("statusCode") String statusCode) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteIntegrationResponse(region, apiId, resourceId, httpMethod, statusCode);
        return Response.noContent().build();
    }

    @PATCH
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration/responses/{statusCode}")
    public Response updateIntegrationResponse(@Context HttpHeaders headers,
                                              @PathParam("apiId") String apiId,
                                              @PathParam("resourceId") String resourceId,
                                              @PathParam("httpMethod") String httpMethod,
                                              @PathParam("statusCode") String statusCode,
                                              String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateIntegrationResponseInput");
        io.floci.aws.services.apigateway.model.IntegrationResponse integrationResponse = service.updateIntegrationResponse(region, apiId, resourceId, httpMethod, statusCode, patchOperations);
        return Response.ok(toIntegrationResponseNode(integrationResponse).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/restapis/{apiId}/authorizers/{authorizerId}")
    public Response getAuthorizer(@Context HttpHeaders headers,
                                  @PathParam("apiId") String apiId,
                                  @PathParam("authorizerId") String authorizerId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toAuthorizerNode(service.getAuthorizer(region, apiId, authorizerId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    private static Integer pageLimit(String limit) {
        return Pagination.parseMaxResults(limit, "limit", "BadRequestException");
    }

    /** An empty query value binds as null, so an explicitly empty {@code position} is read from the URI. */
    private static String requestedPosition(String position, UriInfo uriInfo) {
        return position == null && uriInfo.getQueryParameters().containsKey("position") ? "" : position;
    }

    private <T> Response pageResponse(PaginatedResult<T> page, Function<T, JsonNode> toNode) {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("item");
        page.items().forEach(item -> items.add(toNode.apply(item)));
        if (page.nextToken() != null) {
            root.put("position", page.nextToken());
        }
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/restapis/{apiId}/authorizers")
    public Response getAuthorizers(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                   @QueryParam("limit") String limit, @QueryParam("position") String position,
                                   @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        // Authorizer clashes with the imported API Gateway v2 model
        PaginatedResult<io.floci.aws.services.apigateway.model.Authorizer> page =
                service.getAuthorizerPage(region, apiId, pageLimit(limit), requestedPosition(position, uriInfo));
        return pageResponse(page, this::toAuthorizerNode);
    }

    @GET
    @Path("/restapis/{apiId}/stages/{stageName}/exports/{exportType}")
    @Produces({MediaTypes.APPLICATION_JSON_UTF8, "application/yaml"})
    public Response getExport(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                              @PathParam("stageName") String stageName, @PathParam("exportType") String exportType,
                              @QueryParam("extensions") String extensions) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode document = service.exportRestApi(region, apiId, stageName, exportType, extensions);
        String contentType = MediaType.APPLICATION_JSON;
        for (MediaType acceptable : headers.getAcceptableMediaTypes()) {
            if (acceptable.isCompatible(MediaType.APPLICATION_JSON_TYPE)) {
                break;
            }
            if (acceptable.isCompatible(MediaType.valueOf("application/yaml"))) {
                contentType = "application/yaml";
                break;
            }
        }
        try {
            String body = "application/yaml".equals(contentType)
                    ? JacksonConfig.yamlMapper().writeValueAsString(document) : document.toString();
            return Response.ok(body).type(contentType)
                    .header("Content-Disposition", "attachment; filename=\"" + apiId + "-" + exportType
                            + ("application/yaml".equals(contentType) ? ".yaml" : ".json") + "\"").build();
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot serialize API export", e);
        }
    }

    @GET
    @Path("/restapis/{apiId}/stages/{stageName}")
    public Response getStage(@Context HttpHeaders headers,
                             @PathParam("apiId") String apiId,
                             @PathParam("stageName") String stageName) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toStageNode(service.getStage(region, apiId, stageName)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/restapis/{apiId}/stages")
    public Response getStages(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<io.floci.aws.services.apigateway.model.Stage> stages = service.getStages(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("item");
        stages.forEach(s -> items.add(toStageNode(s)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    // ──────────────────────────── General REST APIs (v1) ────────────────────────────

    @GET
    @Path("/account")
    public Response getAccount(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toAccountNode(service.getAccount(region)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/account")
    public Response updateAccount(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            if (body == null || body.isBlank()) {
                throw new AwsException("BadRequestException", "Request body is required", 400);
            }
            JsonNode node = objectMapper.readTree(body).path("patchOperations");
            if (!node.isArray()) {
                throw new AwsException("BadRequestException", "patchOperations must be an array", 400);
            }

            List<Map<String, String>> patchOperations = new ArrayList<>();
            for (JsonNode operationNode : node) {
                if (operationNode == null || operationNode.isNull() || !operationNode.isObject()) {
                    throw new AwsException("BadRequestException", "Each patch operation must be an object", 400);
                }
                try {
                    Map<String, String> operation = objectMapper.convertValue(operationNode,
                            new TypeReference<Map<String, String>>() {
                            });
                    if (operation == null) {
                        throw new AwsException("BadRequestException", "Each patch operation must be an object", 400);
                    }
                    patchOperations.add(operation);
                } catch (IllegalArgumentException | JacksonException e) {
                    throw new AwsException("BadRequestException", "Invalid patch operation", 400);
                }
            }

            requirePatchOpsInEnum(patchOperations, "updateAccountInput");
            return Response.ok(toAccountNode(service.updateAccount(region, patchOperations)).toString())
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        } catch (JacksonException | IllegalArgumentException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @POST
    @Path("/restapis")
    @Consumes(MediaType.WILDCARD)
    public Response createRestApi(@Context HttpHeaders headers,
                                  @QueryParam("mode") String mode,
                                  @QueryParam("failonwarnings") boolean failOnWarnings,
                                  String body) {
        String region = regionResolver.resolveRegion(headers);
        if ("import".equals(mode)) {
            RestApi api = service.importRestApi(region, body, failOnWarnings);
            return Response.status(201).entity(toApiNode(region, api).toString()).type(MediaType.APPLICATION_JSON).build();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            RestApi api = service.createRestApi(region, request);
            return Response.status(201).entity(toApiNode(region, api).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @PUT
    @Path("/restapis/{apiId}")
    @Consumes(MediaType.WILDCARD)
    public Response putRestApi(@Context HttpHeaders headers,
                               @PathParam("apiId") String apiId,
                               @QueryParam("mode") String mode,
                               @QueryParam("failonwarnings") boolean failOnWarnings,
                               String body) {
        String region = regionResolver.resolveRegion(headers);
        RestApi api = service.putRestApi(region, apiId, mode, body, failOnWarnings);
        return Response.ok(toApiNode(region, api).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/restapis")
    public Response getRestApis(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                @QueryParam("limit") String limit, @QueryParam("position") String position) {
        String region = regionResolver.resolveRegion(headers);
        return pageResponse(service.getRestApiPage(region, pageLimit(limit), requestedPosition(position, uriInfo)),
                api -> toApiNode(region, api));
    }

    @GET
    @Path("/restapis/{apiId}")
    public Response getRestApi(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toApiNode(region, service.getRestApi(region, apiId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}")
    public Response updateRestApi(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateRestApiInput");
        RestApi api = service.updateRestApi(region, apiId, patchOperations);
        return Response.ok(toApiNode(region, api).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}")
    public Response deleteRestApi(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteRestApi(region, apiId);
        return Response.accepted().build();
    }

    // ──────────────────────────── Resources (v1) ────────────────────────────

    @GET
    @Path("/restapis/{apiId}/resources")
    public Response getResources(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                 @QueryParam("embed") List<String> embed,
                                 @QueryParam("limit") String limit, @QueryParam("position") String position,
                                 @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        boolean embedMethods = embed != null && embed.contains("methods");
        return pageResponse(service.getResourcePage(region, apiId, pageLimit(limit), requestedPosition(position, uriInfo)),
                resource -> toResourceNode(resource, embedMethods));
    }

    @GET
    @Path("/restapis/{apiId}/resources/{resourceId}")
    public Response getResource(@Context HttpHeaders headers,
                                @PathParam("apiId") String apiId,
                                @PathParam("resourceId") String resourceId,
                                @QueryParam("embed") List<String> embed) {
        String region = regionResolver.resolveRegion(headers);
        boolean embedMethods = embed != null && embed.contains("methods");
        return Response.ok(toResourceNode(service.getResource(region, apiId, resourceId), embedMethods)).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/resources/{resourceId}")
    public Response updateResource(@Context HttpHeaders headers,
                                   @PathParam("apiId") String apiId,
                                   @PathParam("resourceId") String resourceId,
                                   String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateResourceInput");
        ApiGatewayResource resource = service.updateResource(region, apiId, resourceId, patchOperations);
        return Response.ok(toResourceNode(resource).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @POST
    @Path("/restapis/{apiId}/resources/{parentId}")
    public Response createResource(@Context HttpHeaders headers,
                                   @PathParam("apiId") String apiId,
                                   @PathParam("parentId") String parentId,
                                   String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            ApiGatewayResource resource = service.createResource(region, apiId, parentId, request);
            return Response.status(201).entity(toResourceNode(resource).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/restapis/{apiId}/resources/{resourceId}")
    public Response deleteResource(@Context HttpHeaders headers,
                                   @PathParam("apiId") String apiId,
                                   @PathParam("resourceId") String resourceId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteResource(region, apiId, resourceId);
        return Response.accepted().build();
    }

    // ──────────────────────────── Methods (v1) ────────────────────────────

    @PUT
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}")
    public Response putMethod(@Context HttpHeaders headers,
                              @PathParam("apiId") String apiId,
                              @PathParam("resourceId") String resourceId,
                              @PathParam("httpMethod") String httpMethod,
                              String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            MethodConfig method = service.putMethod(region, apiId, resourceId, httpMethod, request);
            return Response.status(201).entity(toMethodNode(method, resourceId).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}")
    public Response getMethod(@Context HttpHeaders headers,
                              @PathParam("apiId") String apiId,
                              @PathParam("resourceId") String resourceId,
                              @PathParam("httpMethod") String httpMethod) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toMethodNode(service.getMethod(region, apiId, resourceId, httpMethod), resourceId).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}")
    public Response updateMethod(@Context HttpHeaders headers,
                                 @PathParam("apiId") String apiId,
                                 @PathParam("resourceId") String resourceId,
                                 @PathParam("httpMethod") String httpMethod,
                                 String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateMethodInput");
        MethodConfig method = service.updateMethod(region, apiId, resourceId, httpMethod, patchOperations);
        return Response.ok(toMethodNode(method, resourceId).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}")
    public Response deleteMethod(@Context HttpHeaders headers,
                                 @PathParam("apiId") String apiId,
                                 @PathParam("resourceId") String resourceId,
                                 @PathParam("httpMethod") String httpMethod) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteMethod(region, apiId, resourceId, httpMethod);
        return Response.accepted().build();
    }

    // ──────────────────────────── Integrations (v1) ────────────────────────────

    @PUT
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration")
    public Response putIntegration(@Context HttpHeaders headers,
                                   @PathParam("apiId") String apiId,
                                   @PathParam("resourceId") String resourceId,
                                   @PathParam("httpMethod") String httpMethod,
                                   String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            io.floci.aws.services.apigateway.model.Integration integration = service.putIntegration(region, apiId, resourceId, httpMethod, request);
            return Response.status(201).entity(toIntegrationNode(integration, resourceId).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration")
    public Response getIntegration(@Context HttpHeaders headers,
                                   @PathParam("apiId") String apiId,
                                   @PathParam("resourceId") String resourceId,
                                   @PathParam("httpMethod") String httpMethod) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toIntegrationNode(service.getIntegration(region, apiId, resourceId, httpMethod), resourceId).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration")
    public Response updateIntegration(@Context HttpHeaders headers,
                                      @PathParam("apiId") String apiId,
                                      @PathParam("resourceId") String resourceId,
                                      @PathParam("httpMethod") String httpMethod,
                                      String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateIntegrationInput");
        io.floci.aws.services.apigateway.model.Integration integration = service.updateIntegration(region, apiId, resourceId, httpMethod, patchOperations);
        return Response.ok(toIntegrationNode(integration, resourceId).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/resources/{resourceId}/methods/{httpMethod}/integration")
    public Response deleteIntegration(@Context HttpHeaders headers,
                                      @PathParam("apiId") String apiId,
                                      @PathParam("resourceId") String resourceId,
                                      @PathParam("httpMethod") String httpMethod) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteIntegration(region, apiId, resourceId, httpMethod);
        return Response.noContent().build();
    }

    // ──────────────────────────── Deployments & Stages (v1) ────────────────────────────

    @POST
    @Path("/restapis/{apiId}/deployments")
    public Response createDeployment(@Context HttpHeaders headers,
                                     @PathParam("apiId") String apiId,
                                     String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            io.floci.aws.services.apigateway.model.Deployment deployment = service.createDeployment(region, apiId, request);
            return Response.status(201).entity(toDeploymentNode(deployment).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/restapis/{apiId}/deployments")
    public Response getDeployments(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                   @QueryParam("limit") String limit, @QueryParam("position") String position,
                                   @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        return pageResponse(service.getDeploymentsPage(region, apiId, limit, requestedPosition(position, uriInfo)), this::toDeploymentNode);
    }

    @GET
    @Path("/restapis/{apiId}/deployments/{deploymentId}")
    public Response getDeployment(@Context HttpHeaders headers,
                                   @PathParam("apiId") String apiId,
                                   @PathParam("deploymentId") String deploymentId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toDeploymentNode(service.getDeployment(region, apiId, deploymentId)).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/deployments/{deploymentId}")
    public Response updateDeployment(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("deploymentId") String deploymentId, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateDeploymentInput");
        io.floci.aws.services.apigateway.model.Deployment deployment = service.updateDeployment(region, apiId, deploymentId, patchOperations);
        return Response.ok(toDeploymentNode(deployment).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/deployments/{deploymentId}")
    public Response deleteDeployment(@Context HttpHeaders headers,
                                     @PathParam("apiId") String apiId,
                                     @PathParam("deploymentId") String deploymentId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteDeployment(region, apiId, deploymentId);
        return Response.accepted().build();
    }

    @POST
    @Path("/restapis/{apiId}/stages")
    public Response createStage(@Context HttpHeaders headers,
                                @PathParam("apiId") String apiId,
                                String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            io.floci.aws.services.apigateway.model.Stage stage = service.createStage(region, apiId, request);
            return Response.status(201).entity(toStageNode(stage).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @PATCH
    @Path("/restapis/{apiId}/stages/{stageName}")
    public Response updateStage(@Context HttpHeaders headers,
                                @PathParam("apiId") String apiId,
                                @PathParam("stageName") String stageName,
                                String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateStageInput");
        io.floci.aws.services.apigateway.model.Stage stage = service.updateStage(region, apiId, stageName, patchOperations);
        return Response.ok(toStageNode(stage).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/stages/{stageName}")
    public Response deleteStage(@Context HttpHeaders headers,
                                @PathParam("apiId") String apiId,
                                @PathParam("stageName") String stageName) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteStage(region, apiId, stageName);
        return Response.accepted().build();
    }

    // ──────────────────────────── Authorizers, API Keys, Usage Plans (v1) ────────────────────────────

    @POST
    @Path("/restapis/{apiId}/authorizers")
    public Response createAuthorizer(@Context HttpHeaders headers,
                                     @PathParam("apiId") String apiId,
                                     String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            io.floci.aws.services.apigateway.model.Authorizer auth = service.createAuthorizer(region, apiId, request);
            return Response.status(201).entity(toAuthorizerNode(auth).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @PATCH
    @Path("/restapis/{apiId}/authorizers/{authorizerId}")
    public Response updateAuthorizer(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("authorizerId") String authorizerId, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateAuthorizerInput");
        io.floci.aws.services.apigateway.model.Authorizer authorizer = service.updateAuthorizer(region, apiId, authorizerId, patchOperations);
        return Response.ok(toAuthorizerNode(authorizer).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/authorizers/{authorizerId}")
    public Response deleteAuthorizer(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("authorizerId") String authorizerId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteAuthorizer(region, apiId, authorizerId);
        return Response.accepted().build();
    }

    /**
     * CreateApiKey and ImportApiKeys share {@code POST /apikeys} and are told apart by the
     * {@code mode} query parameter, never by media type: botocore sends ImportApiKeys with no
     * Content-Type at all, so a media-type-keyed handler is unreachable from a real client.
     */
    @POST
    @Path("/apikeys")
    @Consumes(MediaType.WILDCARD)
    public Response postApiKeys(@Context HttpHeaders headers,
                                @QueryParam("mode") String mode,
                                @QueryParam("format") String format,
                                @QueryParam("failonwarnings") boolean failOnWarnings,
                                String body) {
        if (mode == null && format == null) {
            return createApiKey(headers, body);
        }
        return importApiKeys(headers, mode, format, failOnWarnings, body);
    }

    private Response createApiKey(HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            ApiKey key = service.createApiKey(region, request);
            return Response.status(201).entity(toApiKeyNode(key).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    private Response importApiKeys(HttpHeaders headers, String mode, String format, boolean failOnWarnings, String body) {
        if (!"import".equals(mode) || !"csv".equals(format)) {
            throw new AwsException("BadRequestException", "mode=import and format=csv are required", 400);
        }
        String region = regionResolver.resolveRegion(headers);
        ApiGatewayService.ImportApiKeysResult result = service.importApiKeys(region, body);
        if (failOnWarnings && !result.warnings().isEmpty()) {
            throw new AwsException("BadRequestException", String.join("; ", result.warnings()), 400);
        }
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode idArray = root.putArray("ids");
        result.ids().forEach(idArray::add);
        ArrayNode warningArray = root.putArray("warnings");
        result.warnings().forEach(warningArray::add);
        return Response.status(201).entity(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/apikeys")
    public Response getApiKeys(@Context HttpHeaders headers,
                               @QueryParam("includeValues") boolean includeValues,
                               @QueryParam("name") String name, @QueryParam("customerId") String customerId,
                               @QueryParam("limit") String limit, @QueryParam("position") String position,
                               @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<ApiKey> page = service.getApiKeyPage(region, name, customerId, pageLimit(limit),
                requestedPosition(position, uriInfo));
        return pageResponse(page, key -> {
            ObjectNode node = toApiKeyNode(key);
            if (!includeValues) {
                node.remove("value");
            }
            return node;
        });
    }

    @GET
    @Path("/apikeys/{apiKeyId}")
    public Response getApiKey(@Context HttpHeaders headers,
                              @PathParam("apiKeyId") String apiKeyId,
                              @QueryParam("includeValue") boolean includeValue) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode node = toApiKeyNode(service.getApiKey(region, apiKeyId));
        if (!includeValue) {
            node.remove("value");
        }
        return Response.ok(node.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/apikeys/{apiKeyId}")
    public Response updateApiKey(@Context HttpHeaders headers,
                                 @PathParam("apiKeyId") String apiKeyId,
                                 String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateApiKeyInput");
        ApiKey key = service.updateApiKey(region, apiKeyId, patchOperations);
        ObjectNode node = toApiKeyNode(key);
        node.remove("value");
        return Response.ok(node.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/apikeys/{apiKeyId}")
    public Response deleteApiKey(@Context HttpHeaders headers,
                                 @PathParam("apiKeyId") String apiKeyId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteApiKey(region, apiKeyId);
        return Response.accepted().build();
    }

    @POST
    @Path("/usageplans")
    public Response createUsagePlan(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode node = readCreateUsagePlanBody(body);
        ApiGatewayRequestShapes.check("CreateUsagePlan", node);
        Map<String, Object> request = objectMapper.convertValue(node, JSON_OBJECT);
        UsagePlan plan = service.createUsagePlan(region, request);
        return Response.status(201).entity(toUsagePlanNode(plan, false).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * A CreateUsagePlan body as API Gateway reads it, measured: a zero-byte body is a missing input,
     * and malformed JSON, trailing content or a body that is neither a JSON object nor an array is a
     * SerializationException without a message. An array is left to the shape check. A fraction is
     * read as a BigDecimal, which the conversion to the request map keeps, so an integer member is
     * truncated from its decimal digits rather than from a double.
     */
    private JsonNode readCreateUsagePlanBody(String body) {
        if (body == null || body.isEmpty()) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("createUsagePlanInput"));
        }
        JsonNode node;
        try {
            node = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(body);
        } catch (JacksonException e) {
            throw new AwsException("SerializationException", null, 400);
        }
        if (node == null || !node.isContainer()) {
            throw new AwsException("SerializationException", null, 400);
        }
        return node;
    }

    @GET
    @Path("/usageplans")
    public Response getUsagePlans(@Context HttpHeaders headers, @QueryParam("keyId") String keyId,
                                  @QueryParam("limit") String limit, @QueryParam("position") String position,
                                  @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<UsagePlan> page = service.getUsagePlanPage(region, keyId, pageLimit(limit), requestedPosition(position, uriInfo));
        return pageResponse(page, p -> toUsagePlanNode(p, false));
    }

    @GET
    @Path("/usageplans/{usagePlanId}")
    public Response getUsagePlan(@Context HttpHeaders headers, @PathParam("usagePlanId") String usagePlanId) {
        String region = regionResolver.resolveRegion(headers);
        UsagePlan plan = service.getUsagePlan(region, usagePlanId);
        ObjectNode node = toUsagePlanNode(plan, true);
        return Response.ok(node.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/usageplans/{usagePlanId}")
    public Response updateUsagePlan(@Context HttpHeaders headers, @PathParam("usagePlanId") String usagePlanId, String body) {
        String region = regionResolver.resolveRegion(headers);
        checkUpdateUsagePlanInput(body);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateUsagePlanInput");
        UsagePlan plan = service.updateUsagePlan(region, usagePlanId, patchOperations);
        return Response.ok(toUsagePlanNode(plan, true).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * UpdateUsagePlan's input model, measured on API Gateway: a member of the wrong JSON type is a
     * SerializationException, then every op outside the model's enum is listed in one
     * ValidationException. A body that is not a JSON object is left to {@link #parsePatchOperations}.
     */
    private void checkUpdateUsagePlanInput(String body) {
        JsonNode node;
        try {
            node = objectMapper.readTree(body);
        } catch (JacksonException | IllegalArgumentException expected) {
            // parsePatchOperations answers a body that is not JSON, as it does for every PATCH operation.
            return;
        }
        if (node == null || !node.isObject()) {
            return;
        }
        ApiGatewayRequestShapes.check("UpdateUsagePlan", node);
        List<String> violations = UsagePlanLimits.opViolations(node.path("patchOperations"), "updateUsagePlanInput");
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    @DELETE
    @Path("/usageplans/{usagePlanId}")
    public Response deleteUsagePlan(@Context HttpHeaders headers, @PathParam("usagePlanId") String usagePlanId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteUsagePlan(region, usagePlanId);
        return Response.accepted().build();
    }

    @POST
    @Path("/usageplans/{usagePlanId}/keys")
    public Response createUsagePlanKey(@Context HttpHeaders headers, @PathParam("usagePlanId") String usagePlanId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            UsagePlanKey key = service.createUsagePlanKey(region, usagePlanId, request);
            return Response.status(201).entity(toUsagePlanKeyNode(key).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    /**
     * {@code GetUsage}. Returns the real response envelope with an entry per attached key and one
     * pair per day of the requested range.
     *
     * <p>Paginated over the API key entries with {@code limit} and {@code position}, defaulting to
     * 25 keys a page.
     *
     * <p>Each pair is {@code [used, remaining]}, not {@code [used, quota]}: measured against real
     * API Gateway, the second element is the quota limit minus the cumulative use so far in the
     * period. The execute path counts each admitted call per key and UTC day, and a plan without a
     * quota reports {@code [0, 0]}, as AWS does.
     */
    @GET
    @Path("/usageplans/{usagePlanId}/usage")
    public Response getUsage(@Context HttpHeaders headers,
                             @PathParam("usagePlanId") String usagePlanId,
                             @QueryParam("startDate") String startDate,
                             @QueryParam("endDate") String endDate,
                             @QueryParam("keyId") String keyId,
                             @QueryParam("limit") String limit,
                             @QueryParam("position") String position,
                             @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        ApiGatewayService.UsageReport report = service.getUsage(region, usagePlanId, startDate, endDate, keyId,
                pageLimit(limit), requestedPosition(position, uriInfo));

        ObjectNode root = objectMapper.createObjectNode();
        // The wire key is "values", not "items": the Usage shape models this map with
        // locationName "values", and "items" is only the SDK-side member name. A body keyed
        // "items" parses to nothing in a real client.
        ObjectNode values = root.putObject("values");
        report.items().forEach((apiKeyId, perDay) -> {
            ArrayNode days = values.putArray(apiKeyId);
            for (long[] pair : perDay) {
                ArrayNode entry = days.addArray();
                entry.add(pair[0]);
                entry.add(pair[1]);
            }
        });
        root.put("usagePlanId", report.usagePlanId());
        root.put("startDate", report.startDate());
        root.put("endDate", report.endDate());
        // Only present when another page exists, matching the terminal page captured from AWS.
        if (report.position() != null) {
            root.put("position", report.position());
        }
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/usageplans/{usagePlanId}/keys")
    public Response getUsagePlanKeys(@Context HttpHeaders headers, @PathParam("usagePlanId") String usagePlanId,
                                     @QueryParam("limit") String limit, @QueryParam("position") String position,
                                     @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<UsagePlanKey> page =
                service.getUsagePlanKeyPage(region, usagePlanId, pageLimit(limit), requestedPosition(position, uriInfo));
        return pageResponse(page, this::toUsagePlanKeyNode);
    }

    @GET
    @Path("/usageplans/{usagePlanId}/keys/{keyId}")
    public Response getUsagePlanKey(@Context HttpHeaders headers, @PathParam("usagePlanId") String usagePlanId, @PathParam("keyId") String keyId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toUsagePlanKeyNode(service.getUsagePlanKey(region, usagePlanId, keyId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/usageplans/{usagePlanId}/keys/{keyId}")
    public Response deleteUsagePlanKey(@Context HttpHeaders headers, @PathParam("usagePlanId") String usagePlanId, @PathParam("keyId") String keyId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteUsagePlanKey(region, usagePlanId, keyId);
        return Response.accepted().build();
    }

    // ──────────────────────────── Gateway Responses (v1) ────────────────────────────

    @PUT
    @Path("/restapis/{apiId}/gatewayresponses/{responseType}")
    public Response putGatewayResponse(@Context HttpHeaders headers,
                                       @PathParam("apiId") String apiId,
                                       @PathParam("responseType") String responseType,
                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = body == null || body.isBlank()
                    ? new HashMap<>()
                    : objectMapper.readValue(body, Map.class);
            GatewayResponse response = service.putGatewayResponse(region, apiId, responseType, request);
            return Response.status(201).entity(toGatewayResponseNode(response).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/restapis/{apiId}/gatewayresponses")
    public Response getGatewayResponses(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<GatewayResponse> responses = service.getGatewayResponses(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("item");
        responses.forEach(response -> items.add(toGatewayResponseNode(response)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/restapis/{apiId}/gatewayresponses/{responseType}")
    public Response getGatewayResponse(@Context HttpHeaders headers,
                                       @PathParam("apiId") String apiId,
                                       @PathParam("responseType") String responseType) {
        String region = regionResolver.resolveRegion(headers);
        GatewayResponse response = service.getGatewayResponse(region, apiId, responseType);
        return Response.ok(toGatewayResponseNode(response).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/gatewayresponses/{responseType}")
    public Response updateGatewayResponse(@Context HttpHeaders headers,
                                          @PathParam("apiId") String apiId,
                                          @PathParam("responseType") String responseType,
                                          String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateGatewayResponseInput");
        GatewayResponse response = service.updateGatewayResponse(region, apiId, responseType, patchOperations);
        return Response.ok(toGatewayResponseNode(response).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/gatewayresponses/{responseType}")
    public Response deleteGatewayResponse(@Context HttpHeaders headers,
                                          @PathParam("apiId") String apiId,
                                          @PathParam("responseType") String responseType) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteGatewayResponse(region, apiId, responseType);
        return Response.accepted().build();
    }

    // ──────────────────────────── Request Validators (v1) ────────────────────────────

    @POST
    @Path("/restapis/{apiId}/requestvalidators")
    public Response createRequestValidator(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            RequestValidator validator = service.createRequestValidator(region, apiId, request);
            return Response.status(201).entity(toRequestValidatorNode(validator).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/restapis/{apiId}/requestvalidators")
    public Response getRequestValidators(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                         @QueryParam("limit") String limit, @QueryParam("position") String position,
                                         @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<RequestValidator> page = service.getRequestValidatorPage(region, apiId, pageLimit(limit),
                requestedPosition(position, uriInfo));
        return pageResponse(page, this::toRequestValidatorNode);
    }

    @GET
    @Path("/restapis/{apiId}/requestvalidators/{validatorId}")
    public Response getRequestValidator(@Context HttpHeaders headers,
                                        @PathParam("apiId") String apiId,
                                        @PathParam("validatorId") String validatorId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toRequestValidatorNode(service.getRequestValidator(region, apiId, validatorId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/requestvalidators/{validatorId}")
    public Response updateRequestValidator(@Context HttpHeaders headers,
                                           @PathParam("apiId") String apiId,
                                           @PathParam("validatorId") String validatorId,
                                           String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateRequestValidatorInput");
        RequestValidator validator = service.updateRequestValidator(region, apiId, validatorId, patchOperations);
        return Response.ok(toRequestValidatorNode(validator).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/requestvalidators/{validatorId}")
    public Response deleteRequestValidator(@Context HttpHeaders headers,
                                           @PathParam("apiId") String apiId,
                                           @PathParam("validatorId") String validatorId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteRequestValidator(region, apiId, validatorId);
        return Response.accepted().build();
    }

    // ──────────────────────────── Models (v1) ────────────────────────────

    @POST
    @Path("/restapis/{apiId}/models")
    public Response createModel(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            io.floci.aws.services.apigateway.model.Model model = service.createModel(region, apiId, request);
            return Response.status(201).entity(toModelNode(model).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/restapis/{apiId}/models")
    public Response getModels(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                              @QueryParam("limit") String limit, @QueryParam("position") String position,
                              @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        // Model clashes with the imported API Gateway v2 model
        PaginatedResult<io.floci.aws.services.apigateway.model.Model> page =
                service.getModelPage(region, apiId, pageLimit(limit), requestedPosition(position, uriInfo));
        return pageResponse(page, this::toModelNode);
    }

    @GET
    @Path("/restapis/{apiId}/models/{modelName}")
    public Response getModel(@Context HttpHeaders headers,
                             @PathParam("apiId") String apiId,
                             @PathParam("modelName") String modelName) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toModelNode(service.getModel(region, apiId, modelName)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/restapis/{apiId}/models/{modelName}/default_template")
    public Response getModelTemplate(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                     @PathParam("modelName") String modelName) {
        String region = regionResolver.resolveRegion(headers);
        String value = service.getModelTemplate(region, apiId, modelName);
        return Response.ok(objectMapper.createObjectNode().put("value", value).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/models/{modelName}")
    public Response updateModel(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("modelName") String modelName, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateModelInput");
        io.floci.aws.services.apigateway.model.Model model = service.updateModel(region, apiId, modelName, patchOperations);
        return Response.ok(toModelNode(model).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/models/{modelName}")
    public Response deleteModel(@Context HttpHeaders headers,
                                @PathParam("apiId") String apiId,
                                @PathParam("modelName") String modelName) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteModel(region, apiId, modelName);
        return Response.accepted().build();
    }

    // ──────────────────────────── Documentation Parts (v1) ────────────────────────────

    @POST
    @Path("/restapis/{apiId}/documentation/parts")
    public Response createDocumentationPart(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                            String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            DocumentationPart part = service.createDocumentationPart(region, apiId, request);
            return Response.status(201).entity(objectMapper.valueToTree(part).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/restapis/{apiId}/documentation/parts")
    public Response getDocumentationParts(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                          @QueryParam("type") String type, @QueryParam("name") String name,
                                          @QueryParam("path") String path,
                                          @QueryParam("locationStatus") String locationStatus,
                                          @QueryParam("limit") String limit, @QueryParam("position") String position,
                                          @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<DocumentationPart> page = service.getDocumentationParts(region, apiId, type, name,
                path, locationStatus, pageLimit(limit), requestedPosition(position, uriInfo));
        return pageResponse(page, part -> objectMapper.valueToTree(part));
    }

    @GET
    @Path("/restapis/{apiId}/documentation/parts/{partId}")
    public Response getDocumentationPart(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                         @PathParam("partId") String partId) {
        String region = regionResolver.resolveRegion(headers);
        DocumentationPart part = service.getDocumentationPart(region, apiId, partId);
        return Response.ok(objectMapper.valueToTree(part).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/restapis/{apiId}/documentation/parts/{partId}")
    public Response updateDocumentationPart(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                            @PathParam("partId") String partId, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> operations = parsePatchOperations(body, "updateDocumentationPartInput");
        DocumentationPart part = service.updateDocumentationPart(region, apiId, partId, operations);
        return Response.ok(objectMapper.valueToTree(part).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/restapis/{apiId}/documentation/parts/{partId}")
    public Response deleteDocumentationPart(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                            @PathParam("partId") String partId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteDocumentationPart(region, apiId, partId);
        return Response.accepted().build();
    }

    // ──────────────────────────── Documentation Versions (v1) ────────────────────────────

    @POST
    @Path("/restapis/{apiId}/documentation/versions")
    public Response createDocumentationVersion(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                               String body) {
        String region = regionResolver.resolveRegion(headers);
        return json(201, toDocumentationVersionNode(
                service.createDocumentationVersion(region, apiId, requestObject(body))));
    }

    @GET
    @Path("/restapis/{apiId}/documentation/versions")
    public Response getDocumentationVersions(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                             @QueryParam("limit") String limit,
                                             @QueryParam("position") String position, @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        return pageResponse(service.getDocumentationVersions(region, apiId, pageLimit(limit),
                requestedPosition(position, uriInfo)), this::toDocumentationVersionNode);
    }

    @GET
    @Path("/restapis/{apiId}/documentation/versions/{version}")
    public Response getDocumentationVersion(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                            @PathParam("version") String version) {
        String region = regionResolver.resolveRegion(headers);
        return json(200, toDocumentationVersionNode(service.getDocumentationVersion(region, apiId, version)));
    }

    @PATCH
    @Path("/restapis/{apiId}/documentation/versions/{version}")
    public Response updateDocumentationVersion(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                               @PathParam("version") String version, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> operations = parsePatchOperations(body, "updateDocumentationVersionInput");
        return json(200, toDocumentationVersionNode(
                service.updateDocumentationVersion(region, apiId, version, operations)));
    }

    @DELETE
    @Path("/restapis/{apiId}/documentation/versions/{version}")
    public Response deleteDocumentationVersion(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                               @PathParam("version") String version) {
        service.deleteDocumentationVersion(regionResolver.resolveRegion(headers), apiId, version);
        return Response.accepted().build();
    }

    private ObjectNode toDocumentationVersionNode(DocumentationVersion version) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("version", version.version());
        node.put("createdDate", version.createdDate());
        if (version.description() != null) {
            node.put("description", version.description());
        }
        return node;
    }

    private static Response json(int status, ObjectNode body) {
        return Response.status(status).entity(body.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    /** The members of a request body, none when it is empty. */
    private Map<String, Object> requestObject(String body) {
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(body, new TypeReference<Map<String, Object>>() {});
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", "Invalid request body: " + e.getMessage(), 400);
        }
    }

    // ──────────────────────────── Client Certificates (v1) ────────────────────────────

    @POST
    @Path("/clientcertificates")
    public Response generateClientCertificate(@Context HttpHeaders headers, String body) {
        Map<String, Object> request = requestObject(body);
        String description = request.get("description") instanceof String text ? text : null;
        return json(201, toClientCertificateNode(clientCertificates.generate(
                regionResolver.resolveRegion(headers), description, requestTags(request.get("tags")))));
    }

    private static Map<String, String> requestTags(Object given) {
        if (given == null) {
            return Map.of();
        }
        if (!(given instanceof Map<?, ?> members)) {
            throw new AwsException("BadRequestException", "tags must be a map of strings.", 400);
        }
        Map<String, String> tags = new HashMap<>();
        members.forEach((key, value) -> {
            if (!(value instanceof String text)) {
                throw new AwsException("BadRequestException", "The value of tag " + key + " must be a string.", 400);
            }
            tags.put(String.valueOf(key), text);
        });
        return tags;
    }

    @GET
    @Path("/clientcertificates")
    public Response getClientCertificates(@Context HttpHeaders headers, @QueryParam("limit") String limit,
                                          @QueryParam("position") String position, @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        return pageResponse(service.getClientCertificates(region, pageLimit(limit),
                requestedPosition(position, uriInfo)), this::toClientCertificateNode);
    }

    @GET
    @Path("/clientcertificates/{certificateId}")
    public Response getClientCertificate(@Context HttpHeaders headers,
                                         @PathParam("certificateId") String certificateId) {
        String region = regionResolver.resolveRegion(headers);
        return json(200, toClientCertificateNode(clientCertificates.get(region, certificateId)));
    }

    @PATCH
    @Path("/clientcertificates/{certificateId}")
    public Response updateClientCertificate(@Context HttpHeaders headers,
                                            @PathParam("certificateId") String certificateId, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> operations = parsePatchOperations(body, "updateClientCertificateInput");
        return json(200, toClientCertificateNode(service.updateClientCertificate(region, certificateId, operations)));
    }

    @DELETE
    @Path("/clientcertificates/{certificateId}")
    public Response deleteClientCertificate(@Context HttpHeaders headers,
                                            @PathParam("certificateId") String certificateId) {
        service.deleteClientCertificate(regionResolver.resolveRegion(headers), certificateId);
        return Response.accepted().build();
    }

    private ObjectNode toClientCertificateNode(ClientCertificate certificate) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("clientCertificateId", certificate.id());
        if (certificate.description() != null) {
            node.put("description", certificate.description());
        }
        node.put("pemEncodedCertificate", certificate.certificatePem());
        node.put("createdDate", certificate.createdDate());
        node.put("expirationDate", certificate.expirationDate());
        if (!certificate.tags().isEmpty()) {
            node.set("tags", objectMapper.valueToTree(certificate.tags()));
        }
        return node;
    }

    // ──────────────────────────── Custom Domains (v1) ────────────────────────────

    @POST
    @Path("/domainnameaccessassociations")
    public Response createAccessAssociation(@Context HttpHeaders headers, String body) {
        DomainNameAccessAssociation link = service.createAccessAssociation(regionResolver.resolveRegion(headers), readJsonBody(body));
        return Response.status(201).entity(objectMapper.writeValueAsString(link)).build();
    }

    @GET
    @Path("/domainnameaccessassociations")
    public Response accessAssociations(@Context HttpHeaders headers, @QueryParam("limit") String limit,
                                       @QueryParam("position") String position, @QueryParam("resourceOwner") String owner) {
        PaginatedResult<DomainNameAccessAssociation> page = service.accessAssociationPage(regionResolver.resolveRegion(headers), pageLimit(limit), position, owner);
        return pageResponse(page, objectMapper::valueToTree);
    }

    @DELETE
    @Path("/domainnameaccessassociations/{association:.+}")
    public Response deleteAccessAssociation(@Context HttpHeaders headers, @PathParam("association") String arn) {
        service.deleteAccessAssociation(regionResolver.resolveRegion(headers), arn, null);
        return Response.accepted().build();
    }

    @POST
    @Path("/rejectdomainnameaccessassociations")
    public Response rejectAccessAssociation(@Context HttpHeaders headers, String body) {
        Map<String, Object> input = readJsonBody(body);
        if (input == null || !(input.get("domainNameAccessAssociationArn") instanceof String arn)
                || !(input.get("domainNameArn") instanceof String domainArn)) {
            throw new AwsException("BadRequestException", "An association ARN and domain ARN are required", 400);
        }
        service.deleteAccessAssociation(regionResolver.resolveRegion(headers), arn, domainArn);
        return Response.accepted().build();
    }

    @POST
    @Path("/v2/domainnames/{name}/routingrules")
    public Response createRoutingRule(@Context HttpHeaders headers, @PathParam("name") String name,
                                      @QueryParam("domainNameId") String id, String body) {
        RoutingRule rule = service.putRoutingRule(regionResolver.resolveRegion(headers), name, id, null, readJsonBody(body));
        return Response.status(201).entity(objectMapper.writeValueAsString(rule)).build();
    }

    @PUT
    @Path("/v2/domainnames/{name}/routingrules/{ruleId}")
    public Response putRoutingRule(@Context HttpHeaders headers, @PathParam("name") String name,
                                   @QueryParam("domainNameId") String id, @PathParam("ruleId") String ruleId, String body) {
        RoutingRule rule = service.putRoutingRule(regionResolver.resolveRegion(headers), name, id, ruleId, readJsonBody(body));
        return Response.ok(objectMapper.writeValueAsString(rule)).build();
    }

    @GET
    @Path("/v2/domainnames/{name}/routingrules/{ruleId}")
    public Response getRoutingRule(@Context HttpHeaders headers, @PathParam("name") String name,
                                   @QueryParam("domainNameId") String id, @PathParam("ruleId") String ruleId) {
        RoutingRule rule = service.getRoutingRule(regionResolver.resolveRegion(headers), name, id, ruleId);
        return Response.ok(objectMapper.writeValueAsString(rule)).build();
    }

    @GET
    @Path("/v2/domainnames/{name}/routingrules")
    public Response listRoutingRules(@Context HttpHeaders headers, @PathParam("name") String name,
                                     @QueryParam("domainNameId") String id, @QueryParam("maxResults") String max,
                                     @QueryParam("nextToken") String token) {
        PaginatedResult<RoutingRule> page = service.routingRulePage(regionResolver.resolveRegion(headers), name, id,
                Pagination.parseMaxResults(max, "maxResults", "BadRequestException"), token);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("routingRules", objectMapper.valueToTree(page.items()));
        if (page.nextToken() != null) root.put("nextToken", page.nextToken());
        return Response.ok(root.toString()).build();
    }

    @DELETE
    @Path("/v2/domainnames/{name}/routingrules/{ruleId}")
    public Response deleteRoutingRule(@Context HttpHeaders headers, @PathParam("name") String name,
                                      @QueryParam("domainNameId") String id, @PathParam("ruleId") String ruleId) {
        service.deleteRoutingRule(regionResolver.resolveRegion(headers), name, id, ruleId);
        return Response.noContent().build();
    }

    @POST
    @Path("/domainnames")
    public Response createDomainName(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            CustomDomain domain = service.createDomainName(region, request);
            return Response.status(201).entity(toDomainNode(region, domain).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/domainnames")
    public Response getDomainNames(@Context HttpHeaders headers,
                                   @QueryParam("limit") String limit, @QueryParam("position") String position,
                                   @Context UriInfo uriInfo) {
        String resourceOwner = uriInfo.getQueryParameters().getFirst("resourceOwner");
        List<String> owners = List.of("SELF", "OTHER_ACCOUNTS");
        if (resourceOwner != null && !owners.contains(resourceOwner)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(resourceOwner, "resourceOwner", owners));
        }
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<CustomDomain> page = service.getDomainNamePage(
                region, pageLimit(limit), requestedPosition(position, uriInfo), resourceOwner);
        return pageResponse(page, domain -> toDomainNode(region, domain));
    }

    @GET
    @Path("/domainnames/{domainName}")
    public Response getDomainName(@Context HttpHeaders headers, @PathParam("domainName") String domainName,
                                  @QueryParam("domainNameId") String domainNameId) {
        String region = regionResolver.resolveRegion(headers);
        CustomDomain domain = service.getDomainName(region, domainName, domainNameId);
        return Response.ok(toDomainNode(region, domain).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/domainnames/{domainName}")
    public Response updateDomainName(@Context HttpHeaders headers, @PathParam("domainName") String domainName,
                                     @QueryParam("domainNameId") String domainNameId, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateDomainNameInput");
        CustomDomain domain = service.updateDomainName(region, domainName, domainNameId, patchOperations);
        return Response.ok(toDomainNode(region, domain).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/domainnames/{domainName}")
    public Response deleteDomainName(@Context HttpHeaders headers, @PathParam("domainName") String domainName,
                                     @QueryParam("domainNameId") String domainNameId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteDomainName(region, domainName, domainNameId);
        return Response.accepted().build();
    }

    // ──────────────────────────── Base Path Mappings (v1) ────────────────────────────

    @POST
    @Path("/domainnames/{domainName}/basepathmappings")
    public Response createBasePathMapping(@Context HttpHeaders headers, @PathParam("domainName") String domainName, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            BasePathMapping mapping = service.createBasePathMapping(region, domainName, request);
            return Response.status(201).entity(toMappingNode(mapping).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/domainnames/{domainName}/basepathmappings")
    public Response getBasePathMappings(@Context HttpHeaders headers, @PathParam("domainName") String domainName,
                                        @QueryParam("limit") String limit, @QueryParam("position") String position,
                                        @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<BasePathMapping> page = service.getBasePathMappingsPage(region, domainName, limit,
                requestedPosition(position, uriInfo));
        return pageResponse(page, this::toMappingNode);
    }

    @GET
    @Path("/domainnames/{domainName}/basepathmappings/{basePath}")
    public Response getBasePathMapping(@Context HttpHeaders headers, @PathParam("domainName") String domainName, @PathParam("basePath") String basePath) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toMappingNode(service.getBasePathMapping(region, domainName, basePath)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/domainnames/{domainName}/basepathmappings/{basePath}")
    public Response updateBasePathMapping(@Context HttpHeaders headers, @PathParam("domainName") String domainName, @PathParam("basePath") String basePath, String body) {
        String region = regionResolver.resolveRegion(headers);
        List<Map<String, String>> patchOperations = parsePatchOperations(body, "updateBasePathMappingInput");
        BasePathMapping mapping = service.updateBasePathMapping(region, domainName, basePath, patchOperations);
        return Response.ok(toMappingNode(mapping).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/domainnames/{domainName}/basepathmappings/{basePath}")
    public Response deleteBasePathMapping(@Context HttpHeaders headers, @PathParam("domainName") String domainName, @PathParam("basePath") String basePath) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteBasePathMapping(region, domainName, basePath);
        return Response.accepted().build();
    }

    // ──────────────────────────── HTTP APIs (v2) ────────────────────────────

    @POST
    @Path("/v2/apis")
    public Response createApi(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Api api = v2Service.createApi(region, request);
            return Response.status(201).entity(toV2ApiNode(api).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @PUT
    @Path("/v2/apis")
    @Consumes(MediaType.WILDCARD)
    public Response importApi(@Context HttpHeaders headers,
                              @QueryParam("basepath") String basePath,
                              @QueryParam("failOnWarnings") Boolean failOnWarnings,
                              String body) {
        String region = regionResolver.resolveRegion(headers);
        Api api = v2OpenApiImporter.importApi(region, extractOpenApiBody(body), basePath,
                Boolean.TRUE.equals(failOnWarnings));
        return Response.status(201).entity(toV2ApiNode(api).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis")
    public Response getApis(@Context HttpHeaders headers,
                            @QueryParam("maxResults") String maxResults,
                            @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<Api> page = v2Service.getApis(region,
                Pagination.parseMaxResults(maxResults, "BadRequestException"), nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        page.items().forEach(a -> items.add(toV2ApiNode(a)));
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        }
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}")
    public Response getApi(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2ApiNode(v2Service.getApi(region, apiId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}")
    public Response deleteApi(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        service.requireNoApiMappings(apiId);
        v2Service.deleteApi(region, apiId);
        return Response.noContent().build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}")
    public Response updateApi(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Api updatedApi = v2Service.updateApi(region, apiId, request);
            return Response.ok(toV2ApiNode(updatedApi).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/v2/apis/{apiId}/cors")
    public Response deleteCorsConfiguration(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteCorsConfiguration(region, apiId);
        return Response.noContent().build();
    }

    @PUT
    @Path("/v2/apis/{apiId}")
    @Consumes(MediaType.WILDCARD)
    public Response reimportApi(@Context HttpHeaders headers,
                                @PathParam("apiId") String apiId,
                                @QueryParam("basepath") String basePath,
                                @QueryParam("failOnWarnings") Boolean failOnWarnings,
                                String body) {
        String region = regionResolver.resolveRegion(headers);
        Api api = v2OpenApiImporter.reimportApi(region, apiId, extractOpenApiBody(body), basePath,
                Boolean.TRUE.equals(failOnWarnings));
        return Response.status(201).entity(toV2ApiNode(api).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * ImportApi/ReimportApi wrap the OpenAPI document in a restJson1 envelope — {@code {"body": "..."}} —
     * unlike the v1 ImportRestApi/PutRestApi pair, which post the document as the raw HTTP body.
     * Fall back to treating the payload as the document itself so a hand-rolled curl still works.
     */
    private String extractOpenApiBody(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new AwsException("BadRequestException", "Body is required for OpenAPI import", 400);
        }
        return ApiGatewayV2OpenApiImporter.restDefinition(payload);
    }

    @POST
    @Path("/v2/apis/{apiId}/routes")
    public Response createRoute(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Route route = v2Service.createRoute(region, apiId, request);
            return Response.status(201).entity(toV2RouteNode(route).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/routes")
    public Response getRoutes(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<Route> routes = v2Service.getRoutes(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        routes.forEach(r -> items.add(toV2RouteNode(r)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/routes/{routeId}")
    public Response getRoute(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("routeId") String routeId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2RouteNode(v2Service.getRoute(region, apiId, routeId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/routes/{routeId}")
    public Response deleteRoute(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("routeId") String routeId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteRoute(region, apiId, routeId);
        return Response.noContent().build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/routes/{routeId}/requestparameters/{requestParameterKey}")
    public Response deleteRouteRequestParameter(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                                @PathParam("routeId") String routeId,
                                                @PathParam("requestParameterKey") String requestParameterKey) {
        v2Service.deleteRouteRequestParameter(regionResolver.resolveRegion(headers), apiId, routeId,
                requestParameterKey);
        return Response.noContent().build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/routes/{routeId}")
    public Response updateRoute(@Context HttpHeaders headers,
                                @PathParam("apiId") String apiId,
                                @PathParam("routeId") String routeId,
                                String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Route updatedRoute = v2Service.updateRoute(region, apiId, routeId, request);
            return Response.ok(toV2RouteNode(updatedRoute).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @POST
    @Path("/v2/apis/{apiId}/integrations")
    public Response createIntegration(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Integration integration = v2Service.createIntegration(region, apiId, request);
            return Response.status(201).entity(toV2IntegrationNode(integration).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/integrations")
    public Response getIntegrations(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<Integration> integrations = v2Service.getIntegrations(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        integrations.forEach(i -> items.add(toV2IntegrationNode(i)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/integrations/{integrationId}")
    public Response getIntegration(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("integrationId") String integrationId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2IntegrationNode(v2Service.getIntegration(region, apiId, integrationId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/integrations/{integrationId}")
    public Response deleteIntegration(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("integrationId") String integrationId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteIntegration(region, apiId, integrationId);
        return Response.noContent().build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/integrations/{integrationId}")
    public Response updateV2Integration(@Context HttpHeaders headers,
                                        @PathParam("apiId") String apiId,
                                        @PathParam("integrationId") String integrationId,
                                        String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Integration integration = v2Service.updateIntegration(region, apiId, integrationId, request);
            return Response.ok(toV2IntegrationNode(integration).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── VPC Links (v1) ────────────────────────────

    @POST
    @Path("/vpclinks")
    public Response createV1VpcLink(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            io.floci.aws.services.apigateway.model.VpcLink link =
                    service.createVpcLink(region, request);
            // AWS provisions asynchronously and answers 202 Accepted.
            return Response.status(202).entity(toV1VpcLinkNode(link).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/vpclinks")
    public Response getV1VpcLinks(@Context HttpHeaders headers,
                                  @QueryParam("limit") String limit, @QueryParam("position") String position,
                                  @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        // VpcLink clashes with the imported API Gateway v2 model
        PaginatedResult<io.floci.aws.services.apigateway.model.VpcLink> page =
                service.getVpcLinkPage(region, pageLimit(limit), requestedPosition(position, uriInfo));
        return pageResponse(page, this::toV1VpcLinkNode);
    }

    @GET
    @Path("/vpclinks/{vpcLinkId}")
    public Response getV1VpcLink(@Context HttpHeaders headers,
                                 @PathParam("vpcLinkId") String vpcLinkId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV1VpcLinkNode(service.getVpcLink(region, vpcLinkId)).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/vpclinks/{vpcLinkId}")
    public Response updateV1VpcLink(@Context HttpHeaders headers,
                                    @PathParam("vpcLinkId") String vpcLinkId,
                                    String body) {
        String region = regionResolver.resolveRegion(headers);
        io.floci.aws.services.apigateway.model.VpcLink link =
                service.updateVpcLink(region, vpcLinkId, parsePatchOperations(body, "updateVpcLinkInput"));
        return Response.ok(toV1VpcLinkNode(link).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/vpclinks/{vpcLinkId}")
    public Response deleteV1VpcLink(@Context HttpHeaders headers,
                                    @PathParam("vpcLinkId") String vpcLinkId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteVpcLink(region, vpcLinkId);
        return Response.accepted().build();
    }

    private ObjectNode toV1VpcLinkNode(io.floci.aws.services.apigateway.model.VpcLink link) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", link.getId());
        node.put("name", link.getName());
        if (link.getDescription() != null) node.put("description", link.getDescription());
        ArrayNode arns = node.putArray("targetArns");
        link.getTargetArns().forEach(arns::add);
        node.put("status", link.getStatus());
        if (link.getStatusMessage() != null) node.put("statusMessage", link.getStatusMessage());
        if (!link.getTags().isEmpty()) {
            ObjectNode tags = node.putObject("tags");
            link.getTags().forEach(tags::put);
        }
        return node;
    }

    // ──────────────────────────── VPC Links (v2) ────────────────────────────

    @POST
    @Path("/v2/vpclinks")
    public Response createVpcLink(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            VpcLink link = v2Service.createVpcLink(region, request);
            return Response.status(201).entity(toV2VpcLinkNode(link).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/vpclinks")
    public Response getVpcLinks(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        List<VpcLink> links = v2Service.getVpcLinks(region);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        links.forEach(l -> items.add(toV2VpcLinkNode(l)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/vpclinks/{vpcLinkId}")
    public Response getVpcLink(@Context HttpHeaders headers, @PathParam("vpcLinkId") String vpcLinkId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2VpcLinkNode(v2Service.getVpcLink(region, vpcLinkId)).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/v2/vpclinks/{vpcLinkId}")
    public Response updateVpcLink(@Context HttpHeaders headers,
                                  @PathParam("vpcLinkId") String vpcLinkId,
                                  String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            VpcLink link = v2Service.updateVpcLink(region, vpcLinkId, request);
            return Response.ok(toV2VpcLinkNode(link).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/v2/vpclinks/{vpcLinkId}")
    public Response deleteVpcLink(@Context HttpHeaders headers, @PathParam("vpcLinkId") String vpcLinkId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteVpcLink(region, vpcLinkId);
        return Response.accepted().build();
    }

    // ──────────────────────────── Custom Domains (v2) ────────────────────────────
    //
    // A custom domain is one resource in AWS, reachable through both APIs, so these read and write
    // the same records the v1 endpoints do. That also means a domain created here resolves through
    // the Host-header routing that already exists for v1.

    @POST
    @Path("/v2/domainnames")
    public Response createV2DomainName(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        Map<String, Object> request = readJsonBody(body);
        CustomDomain domain = service.createV2DomainName(region, request);
        return Response.status(201).entity(toV2DomainNode(region, domain).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/domainnames")
    public Response getV2DomainNames(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        service.getDomainNames(region).forEach(d -> items.add(toV2DomainNode(region, d)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/domainnames/{domainName}")
    public Response getV2DomainName(@Context HttpHeaders headers, @PathParam("domainName") String domainName) {
        String region = regionResolver.resolveRegion(headers);
        CustomDomain domain = service.getDomainName(region, domainName);
        return Response.ok(toV2DomainNode(region, domain).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * {@code UpdateDomainName}: the body's configuration replaces the domain's as a whole, and a body
     * without one changes nothing.
     */
    @PATCH
    @Path("/v2/domainnames/{domainName}")
    public Response updateV2DomainName(@Context HttpHeaders headers, @PathParam("domainName") String domainName,
                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        Map<String, Object> request = readJsonBody(body);
        CustomDomain domain = service.updateV2DomainName(region, domainName, request);
        return Response.ok(toV2DomainNode(region, domain).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/domainnames/{domainName}")
    public Response deleteV2DomainName(@Context HttpHeaders headers, @PathParam("domainName") String domainName) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteDomainName(region, domainName);
        return Response.noContent().build();
    }

    // ──────────────────────────── API Mappings (v2) ────────────────────────────

    @POST
    @Path("/v2/domainnames/{domainName}/apimappings")
    public Response createApiMapping(@Context HttpHeaders headers,
                                     @PathParam("domainName") String domainName,
                                     String body) {
        String region = regionResolver.resolveRegion(headers);
        Map<String, Object> request = readJsonBody(body);
        if (request.get("apiId") == null || request.get("stage") == null) {
            throw new AwsException("BadRequestException", "apiId and stage are required", 400);
        }
        String apiId = String.valueOf(request.get("apiId"));
        String stage = String.valueOf(request.get("stage"));
        String apiMappingKey = request.get("apiMappingKey") == null
                ? null
                : String.valueOf(request.get("apiMappingKey"));
        StoredMapping created = service.createApiMapping(region, domainName, apiMappingKey, apiId, stage);
        return Response.status(201).entity(toApiMappingNode(created).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/domainnames/{domainName}/apimappings")
    public Response getApiMappings(@Context HttpHeaders headers, @PathParam("domainName") String domainName) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        service.getApiMappings(region, domainName).forEach(mapping -> items.add(toApiMappingNode(mapping)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/domainnames/{domainName}/apimappings/{apiMappingId}")
    public Response getApiMapping(@Context HttpHeaders headers,
                                  @PathParam("domainName") String domainName,
                                  @PathParam("apiMappingId") String apiMappingId) {
        String region = regionResolver.resolveRegion(headers);
        StoredMapping found = service.getApiMapping(region, domainName, apiMappingId);
        return Response.ok(toApiMappingNode(found).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * {@code UpdateApiMapping}: what the body leaves out keeps its value, as on AWS, and the mapping
     * keeps its id through a change of key.
     */
    @PATCH
    @Path("/v2/domainnames/{domainName}/apimappings/{apiMappingId}")
    public Response updateApiMapping(@Context HttpHeaders headers,
                                     @PathParam("domainName") String domainName,
                                     @PathParam("apiMappingId") String apiMappingId,
                                     String body) {
        String region = regionResolver.resolveRegion(headers);
        Map<String, Object> request = readJsonBody(body);
        StoredMapping updated = service.updateApiMapping(region, domainName, apiMappingId, request);
        return Response.ok(toApiMappingNode(updated).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/domainnames/{domainName}/apimappings/{apiMappingId}")
    public Response deleteApiMapping(@Context HttpHeaders headers,
                                     @PathParam("domainName") String domainName,
                                     @PathParam("apiMappingId") String apiMappingId) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteApiMapping(region, domainName, apiMappingId);
        return Response.noContent().build();
    }

    // ──────────────────────────── Route Responses (v2) ────────────────────────────

    @POST
    @Path("/v2/apis/{apiId}/routes/{routeId}/routeresponses")
    public Response createRouteResponse(@Context HttpHeaders headers,
                                        @PathParam("apiId") String apiId,
                                        @PathParam("routeId") String routeId,
                                        String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            RouteResponse rr = v2Service.createRouteResponse(region, apiId, routeId, request);
            return Response.status(201).entity(toV2RouteResponseNode(rr).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/routes/{routeId}/routeresponses/{routeResponseId}")
    public Response getRouteResponse(@Context HttpHeaders headers,
                                     @PathParam("apiId") String apiId,
                                     @PathParam("routeId") String routeId,
                                     @PathParam("routeResponseId") String routeResponseId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2RouteResponseNode(v2Service.getRouteResponse(region, apiId, routeId, routeResponseId)).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/routes/{routeId}/routeresponses")
    public Response getRouteResponses(@Context HttpHeaders headers,
                                      @PathParam("apiId") String apiId,
                                      @PathParam("routeId") String routeId) {
        String region = regionResolver.resolveRegion(headers);
        List<RouteResponse> routeResponses = v2Service.getRouteResponses(region, apiId, routeId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        routeResponses.forEach(rr -> items.add(toV2RouteResponseNode(rr)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/routes/{routeId}/routeresponses/{routeResponseId}")
    public Response updateRouteResponse(@Context HttpHeaders headers,
                                        @PathParam("apiId") String apiId,
                                        @PathParam("routeId") String routeId,
                                        @PathParam("routeResponseId") String routeResponseId,
                                        String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            RouteResponse rr = v2Service.updateRouteResponse(region, apiId, routeId, routeResponseId, request);
            return Response.ok(toV2RouteResponseNode(rr).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/v2/apis/{apiId}/routes/{routeId}/routeresponses/{routeResponseId}")
    public Response deleteRouteResponse(@Context HttpHeaders headers,
                                        @PathParam("apiId") String apiId,
                                        @PathParam("routeId") String routeId,
                                        @PathParam("routeResponseId") String routeResponseId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteRouteResponse(region, apiId, routeId, routeResponseId);
        return Response.noContent().build();
    }

    // ──────────────────────────── Integration Responses (v2) ────────────────────────────

    @POST
    @Path("/v2/apis/{apiId}/integrations/{integrationId}/integrationresponses")
    public Response createIntegrationResponse(@Context HttpHeaders headers,
                                              @PathParam("apiId") String apiId,
                                              @PathParam("integrationId") String integrationId,
                                              String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            IntegrationResponse ir = v2Service.createIntegrationResponse(region, apiId, integrationId, request);
            return Response.status(201).entity(toV2IntegrationResponseNode(ir).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/integrations/{integrationId}/integrationresponses/{integrationResponseId}")
    public Response getIntegrationResponse(@Context HttpHeaders headers,
                                           @PathParam("apiId") String apiId,
                                           @PathParam("integrationId") String integrationId,
                                           @PathParam("integrationResponseId") String integrationResponseId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2IntegrationResponseNode(v2Service.getIntegrationResponse(region, apiId, integrationId, integrationResponseId)).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/integrations/{integrationId}/integrationresponses")
    public Response getIntegrationResponses(@Context HttpHeaders headers,
                                            @PathParam("apiId") String apiId,
                                            @PathParam("integrationId") String integrationId) {
        String region = regionResolver.resolveRegion(headers);
        List<IntegrationResponse> integrationResponses = v2Service.getIntegrationResponses(region, apiId, integrationId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        integrationResponses.forEach(ir -> items.add(toV2IntegrationResponseNode(ir)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/integrations/{integrationId}/integrationresponses/{integrationResponseId}")
    public Response updateIntegrationResponse(@Context HttpHeaders headers,
                                              @PathParam("apiId") String apiId,
                                              @PathParam("integrationId") String integrationId,
                                              @PathParam("integrationResponseId") String integrationResponseId,
                                              String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            IntegrationResponse ir = v2Service.updateIntegrationResponse(region, apiId, integrationId, integrationResponseId, request);
            return Response.ok(toV2IntegrationResponseNode(ir).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/v2/apis/{apiId}/integrations/{integrationId}/integrationresponses/{integrationResponseId}")
    public Response deleteIntegrationResponse(@Context HttpHeaders headers,
                                              @PathParam("apiId") String apiId,
                                              @PathParam("integrationId") String integrationId,
                                              @PathParam("integrationResponseId") String integrationResponseId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteIntegrationResponse(region, apiId, integrationId, integrationResponseId);
        return Response.noContent().build();
    }

    @POST
    @Path("/v2/apis/{apiId}/authorizers")
    public Response createV2Authorizer(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Authorizer authorizer = v2Service.createAuthorizer(region, apiId, request);
            return Response.status(201).entity(toV2AuthorizerNode(authorizer).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/authorizers")
    public Response getV2Authorizers(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<Authorizer> authorizers = v2Service.getAuthorizers(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        authorizers.forEach(a -> items.add(toV2AuthorizerNode(a)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/authorizers/{authorizerId}")
    public Response getV2Authorizer(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("authorizerId") String authorizerId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2AuthorizerNode(v2Service.getAuthorizer(region, apiId, authorizerId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/authorizers/{authorizerId}")
    public Response deleteV2Authorizer(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("authorizerId") String authorizerId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteAuthorizer(region, apiId, authorizerId);
        return Response.noContent().build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/authorizers/{authorizerId}")
    public Response updateV2Authorizer(@Context HttpHeaders headers,
                                       @PathParam("apiId") String apiId,
                                       @PathParam("authorizerId") String authorizerId,
                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Authorizer authorizer = v2Service.updateAuthorizer(region, apiId, authorizerId, request);
            return Response.ok(toV2AuthorizerNode(authorizer).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @POST
    @Path("/v2/apis/{apiId}/stages")
    public Response createV2Stage(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Stage stage = v2Service.createStage(region, apiId, request);
            return Response.status(201).entity(toV2StageNode(stage).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/stages")
    public Response getV2Stages(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<Stage> stages = v2Service.getStages(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        stages.forEach(s -> items.add(toV2StageNode(s)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/stages/{stageName}")
    public Response getV2Stage(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("stageName") String stageName) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2StageNode(v2Service.getStage(region, apiId, stageName)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/stages/{stageName}")
    public Response deleteV2Stage(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("stageName") String stageName) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteStage(region, apiId, stageName);
        return Response.noContent().build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/stages/{stageName}/accesslogsettings")
    public Response deleteAccessLogSettings(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                            @PathParam("stageName") String stageName) {
        v2Service.deleteAccessLogSettings(regionResolver.resolveRegion(headers), apiId, stageName);
        return Response.noContent().build();
    }

    // A route key, "GET /pets", holds a slash, which a client sends encoded.
    @DELETE
    @Path("/v2/apis/{apiId}/stages/{stageName}/routesettings/{routeKey: .+}")
    public Response deleteRouteSettings(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                        @PathParam("stageName") String stageName,
                                        @PathParam("routeKey") String routeKey) {
        v2Service.deleteRouteSettings(regionResolver.resolveRegion(headers), apiId, stageName, routeKey);
        return Response.noContent().build();
    }

    // The model gives 204, and API Gateway answers 200 with an empty object.
    @DELETE
    @Path("/v2/apis/{apiId}/stages/{stageName}/cache/authorizers")
    public Response resetAuthorizersCache(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                          @PathParam("stageName") String stageName) {
        v2Service.resetAuthorizersCache(regionResolver.resolveRegion(headers), apiId, stageName);
        return Response.ok("{}").type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/stages/{stageName}")
    public Response updateV2Stage(@Context HttpHeaders headers,
                                  @PathParam("apiId") String apiId,
                                  @PathParam("stageName") String stageName,
                                  String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Stage stage = v2Service.updateStage(region, apiId, stageName, request);
            return Response.ok(toV2StageNode(stage).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @POST
    @Path("/v2/apis/{apiId}/deployments")
    public Response createV2Deployment(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Deployment deployment = v2Service.createDeployment(region, apiId, request);
            return Response.status(201).entity(toV2DeploymentNode(deployment).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/deployments")
    public Response getV2Deployments(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<Deployment> deployments = v2Service.getDeployments(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        deployments.forEach(d -> items.add(toV2DeploymentNode(d)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/deployments/{deploymentId}")
    public Response getV2Deployment(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("deploymentId") String deploymentId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2DeploymentNode(v2Service.getDeployment(region, apiId, deploymentId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/deployments/{deploymentId}")
    public Response deleteV2Deployment(@Context HttpHeaders headers, @PathParam("apiId") String apiId, @PathParam("deploymentId") String deploymentId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteDeployment(region, apiId, deploymentId);
        return Response.noContent().build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/deployments/{deploymentId}")
    public Response updateV2Deployment(@Context HttpHeaders headers,
                                       @PathParam("apiId") String apiId,
                                       @PathParam("deploymentId") String deploymentId,
                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Deployment deployment = v2Service.updateDeployment(region, apiId, deploymentId, request);
            return Response.ok(toV2DeploymentNode(deployment).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── Models (v2) ────────────────────────────

    @POST
    @Path("/v2/apis/{apiId}/models")
    public Response createV2Model(@Context HttpHeaders headers, @PathParam("apiId") String apiId, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Model model = v2Service.createModel(region, apiId, request);
            return Response.status(201).entity(toV2ModelNode(model).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/v2/apis/{apiId}/models")
    public Response getV2Models(@Context HttpHeaders headers, @PathParam("apiId") String apiId) {
        String region = regionResolver.resolveRegion(headers);
        List<Model> models = v2Service.getModels(region, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        models.forEach(m -> items.add(toV2ModelNode(m)));
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/models/{modelId}")
    public Response getV2Model(@Context HttpHeaders headers,
                               @PathParam("apiId") String apiId,
                               @PathParam("modelId") String modelId) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(toV2ModelNode(v2Service.getModel(region, apiId, modelId)).toString()).type(MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/models/{modelId}/template")
    public Response getV2ModelTemplate(@Context HttpHeaders headers, @PathParam("apiId") String apiId,
                                     @PathParam("modelId") String modelId) {
        String region = regionResolver.resolveRegion(headers);
        String value = v2Service.getModelTemplate(region, apiId, modelId);
        return Response.ok(objectMapper.createObjectNode().put("value", value).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    @PATCH
    @Path("/v2/apis/{apiId}/models/{modelId}")
    public Response updateV2Model(@Context HttpHeaders headers,
                                  @PathParam("apiId") String apiId,
                                  @PathParam("modelId") String modelId,
                                  String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Model model = v2Service.updateModel(region, apiId, modelId, request);
            return Response.ok(toV2ModelNode(model).toString()).type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/v2/apis/{apiId}/models/{modelId}")
    public Response deleteV2Model(@Context HttpHeaders headers,
                                  @PathParam("apiId") String apiId,
                                  @PathParam("modelId") String modelId) {
        String region = regionResolver.resolveRegion(headers);
        v2Service.deleteModel(region, apiId, modelId);
        return Response.noContent().build();
    }

    // ──────────────────────────── Tagging (v2) ────────────────────────────

    @POST
    @Path("/v2/tags/{resourceArn: .+}")
    public Response tagResource(@Context HttpHeaders headers,
                                @PathParam("resourceArn") String resourceArn,
                                String body) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            @SuppressWarnings("unchecked")
            Map<String, String> tags = (Map<String, String>) request.get("tags");
            v2Service.tagResource(resourceArn, tags);
            return Response.status(201).entity("{}").type(MediaType.APPLICATION_JSON).build();
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/v2/tags/{resourceArn: .+}")
    public Response untagResource(@Context HttpHeaders headers,
                                  @PathParam("resourceArn") String resourceArn,
                                  @QueryParam("tagKeys") List<String> tagKeys) {
        v2Service.untagResource(resourceArn,
                tagKeys != null ? tagKeys : Collections.emptyList());
        return Response.noContent().build();
    }

    @GET
    @Path("/v2/tags/{resourceArn: .+}")
    public Response getTagsForResource(@Context HttpHeaders headers,
                                       @PathParam("resourceArn") String resourceArn) {
        Map<String, String> tags = v2Service.getTags(resourceArn);
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode tagsNode = root.putObject("tags");
        tags.forEach(tagsNode::put);
        return Response.ok(root.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private ObjectNode toApiNode(String region, RestApi api) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", api.getId());
        node.put("name", api.getName());
        if (api.getDescription() != null) node.put("description", api.getDescription());
        node.put("createdDate", api.getCreatedDate());
        node.put("apiStatus", "AVAILABLE");
        if (api.getWarnings() != null && !api.getWarnings().isEmpty()) {
            ArrayNode warnings = node.putArray("warnings");
            api.getWarnings().forEach(warnings::add);
        }
        if (api.getTags() != null && !api.getTags().isEmpty()) {
            ObjectNode tagsNode = objectMapper.createObjectNode();
            api.getTags().forEach(tagsNode::put);
            node.set("tags", tagsNode);
        }

        if (api.getBinaryMediaTypes() != null && !api.getBinaryMediaTypes().isEmpty()) {
            ArrayNode binaryTypes = node.putArray("binaryMediaTypes");
            api.getBinaryMediaTypes().forEach(binaryTypes::add);
        }

        EndpointConfiguration epConfig = api.getEndpointConfiguration();
        if (epConfig == null) {
            epConfig = new EndpointConfiguration();
            epConfig.setTypes(List.of(EndpointType.REGIONAL));
        }

        ObjectNode epNode = objectMapper.createObjectNode();
        ArrayNode types = epNode.putArray("types");
        epConfig.getTypes().forEach(t -> types.add(t.name()));
        ArrayNode vpcIds = epNode.putArray("vpcEndpointIds");
        epConfig.getVpcEndpointIds().forEach(vpcIds::add);
        node.set("endpointConfiguration", epNode);

        // The root resource is created with the API and is already reachable through
        // GetResources, but AWS also reports its id on the API itself. Terraform reads it
        // as aws_api_gateway_rest_api.root_resource_id, which is how the first resource
        // under "/" gets its parent, so leaving it out breaks the conventional way of
        // building a REST API.
        if (api.getRootResourceId() != null) {
            node.put("rootResourceId", api.getRootResourceId());
        } else {
            service.findRootResourceId(region, api.getId()).ifPresent(id -> node.put("rootResourceId", id));
        }

        node.put("apiKeySource", api.getApiKeySource());
        // Absent while compression is off, as on AWS.
        if (api.getMinimumCompressionSize() != null) {
            node.put("minimumCompressionSize", api.getMinimumCompressionSize());
        }
        node.put("disableExecuteApiEndpoint", api.isDisableExecuteApiEndpoint());

        // AWS returns the policy JSON-escaped inside the string ({\"Version\":...}), and the
        // Terraform provider unquotes it on read, so a raw document here would fail to parse.
        if (api.getPolicy() != null) {
            node.put("policy", escapePolicy(service.policyAsKept(api)));
        }

        return node;
    }

    // Full JSON string escaping, not just quotes: a pretty-printed policy carries newlines, and
    // those must be escaped too or the provider's quote-and-unquote step fails to parse it.
    private static String escapePolicy(String policy) {
        return new String(JsonStringEncoder.getInstance().quoteAsCharArray(policy));
    }

    private ObjectNode toResourceNode(ApiGatewayResource r) {
        return toResourceNode(r, false);
    }

    private ObjectNode toResourceNode(ApiGatewayResource r, boolean embedMethods) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", r.getId());
        if (r.getParentId() != null) node.put("parentId", r.getParentId());
        if (r.getPathPart() != null) node.put("pathPart", r.getPathPart());
        node.put("path", r.getPath());
        if (!r.getResourceMethods().isEmpty()) {
            ObjectNode methods = node.putObject("resourceMethods");
            r.getResourceMethods().forEach((httpMethod, method) -> methods.set(httpMethod,
                    embedMethods ? toMethodNode(method, r.getId()) : objectMapper.createObjectNode()));
        }
        return node;
    }

    private ObjectNode toMethodNode(MethodConfig m, String resourceId) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("httpMethod", m.getHttpMethod());
        node.put("authorizationType", m.getAuthorizationType());
        node.put("apiKeyRequired", m.isApiKeyRequired());
        if (m.getOperationName() != null) {
            node.put("operationName", m.getOperationName());
        }
        if (m.getAuthorizerId() != null) node.put("authorizerId", m.getAuthorizerId());
        if (m.getAuthorizationScopes() != null && !m.getAuthorizationScopes().isEmpty()) {
            node.set("authorizationScopes", objectMapper.valueToTree(m.getAuthorizationScopes()));
        }
        if (m.getRequestValidatorId() != null) node.put("requestValidatorId", m.getRequestValidatorId());
        if (m.getRequestParameters() != null && !m.getRequestParameters().isEmpty()) {
            ObjectNode params = node.putObject("requestParameters");
            m.getRequestParameters().forEach(params::put);
        }
        if (m.getRequestModels() != null && !m.getRequestModels().isEmpty()) {
            ObjectNode models = objectMapper.createObjectNode();
            m.getRequestModels().forEach(models::put);
            node.set("requestModels", models);
        }
        if (m.getMethodIntegration() != null) {
            node.set("methodIntegration", toIntegrationNode(m.getMethodIntegration(), resourceId));
        }
        if (!m.getMethodResponses().isEmpty()) {
            ObjectNode responses = node.putObject("methodResponses");
            m.getMethodResponses().forEach((status, response) -> responses.set(status, toMethodResponseNode(response)));
        }
        return node;
    }

    private ObjectNode toMethodResponseNode(MethodResponse r) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("statusCode", r.statusCode());
        if (r.responseParameters() != null && !r.responseParameters().isEmpty()) {
            ObjectNode parameters = node.putObject("responseParameters");
            r.responseParameters().forEach(parameters::put);
        }
        return node;
    }

    private ObjectNode toIntegrationNode(io.floci.aws.services.apigateway.model.Integration i,
                                         String resourceId) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("type", i.getType());
        node.put("httpMethod", i.getHttpMethod());
        node.put("uri", i.getUri());
        node.put("passthroughBehavior", i.getPassthroughBehavior());
        if (i.getContentHandling() != null) node.put("contentHandling", i.getContentHandling());
        node.put("timeoutInMillis", i.getTimeoutInMillis() != null ? i.getTimeoutInMillis() : 29000);
        if (i.getConnectionType() != null) node.put("connectionType", i.getConnectionType());
        if (i.getConnectionId() != null) node.put("connectionId", i.getConnectionId());
        if (i.getCredentials() != null) node.put("credentials", i.getCredentials());
        node.put("cacheNamespace", i.getCacheNamespace() != null ? i.getCacheNamespace() : resourceId);
        ArrayNode keys = node.putArray("cacheKeyParameters");
        i.getCacheKeyParameters().forEach(keys::add);
        node.put("responseTransferMode", i.getResponseTransferMode());
        if (i.getTlsConfig() != null) {
            node.putObject("tlsConfig")
                    .put("insecureSkipVerification", i.getTlsConfig().isInsecureSkipVerification());
        }
        // Mapping configuration is what IaC tools diff against — omitting it read as drift.
        if (!i.getRequestParameters().isEmpty()) {
            ObjectNode params = node.putObject("requestParameters");
            i.getRequestParameters().forEach(params::put);
        }
        if (!i.getRequestTemplates().isEmpty()) {
            ObjectNode templates = node.putObject("requestTemplates");
            i.getRequestTemplates().forEach(templates::put);
        }
        if (!i.getIntegrationResponses().isEmpty()) {
            ObjectNode responses = node.putObject("integrationResponses");
            i.getIntegrationResponses().forEach((status, ir) ->
                    responses.set(status, toIntegrationResponseNode(ir)));
        }
        return node;
    }

    private ObjectNode toIntegrationResponseNode(io.floci.aws.services.apigateway.model.IntegrationResponse r) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("statusCode", r.statusCode());
        node.put("selectionPattern", r.selectionPattern());
        if (r.contentHandling() != null) node.put("contentHandling", r.contentHandling());
        if (r.responseParameters() != null && !r.responseParameters().isEmpty()) {
            ObjectNode params = node.putObject("responseParameters");
            r.responseParameters().forEach(params::put);
        }
        if (r.responseTemplates() != null && !r.responseTemplates().isEmpty()) {
            ObjectNode templates = node.putObject("responseTemplates");
            r.responseTemplates().forEach(templates::put);
        }
        return node;
    }

    private ObjectNode toDeploymentNode(io.floci.aws.services.apigateway.model.Deployment d) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", d.id());
        if (d.description() != null) node.put("description", d.description());
        node.put("createdDate", d.createdDate());
        return node;
    }

    private ObjectNode toStageNode(io.floci.aws.services.apigateway.model.Stage s) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("stageName", s.getStageName());
        node.put("deploymentId", s.getDeploymentId());
        if (s.getDescription() != null) node.put("description", s.getDescription());
        node.put("createdDate", s.getCreatedDate());
        node.put("lastUpdatedDate", s.getLastUpdatedDate());
        node.put("cacheClusterEnabled", s.isCacheClusterEnabled());
        node.put("cacheClusterStatus", s.getCacheClusterStatus());
        if (s.getCacheClusterSize() != null) node.put("cacheClusterSize", s.getCacheClusterSize());
        node.put("tracingEnabled", s.isTracingEnabled());
        if (s.getClientCertificateId() != null) {
            node.put("clientCertificateId", s.getClientCertificateId());
        }
        if (s.getDocumentationVersion() != null) {
            node.put("documentationVersion", s.getDocumentationVersion());
        }
        if (s.getAccessLogSettings() != null) {
            ObjectNode logs = node.putObject("accessLogSettings");
            if (s.getAccessLogSettings().destinationArn() != null) {
                logs.put("destinationArn", s.getAccessLogSettings().destinationArn());
            }
            if (s.getAccessLogSettings().format() != null) {
                logs.put("format", s.getAccessLogSettings().format());
            }
        }
        if (!s.getTags().isEmpty()) {
            ObjectNode tags = node.putObject("tags");
            s.getTags().forEach(tags::put);
        }
        if (!s.getVariables().isEmpty()) {
            ObjectNode vars = node.putObject("variables");
            s.getVariables().forEach(vars::put);
        }
        if (!s.getMethodSettings().isEmpty()) {
            ObjectNode methodSettings = node.putObject("methodSettings");
            s.getMethodSettings().forEach((key, setting) -> methodSettings.set(key, toMethodSettingNode(setting)));
        }
        return node;
    }

    private ObjectNode toMethodSettingNode(MethodSetting setting) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("metricsEnabled", setting.isMetricsEnabled());
        if (setting.getLoggingLevel() != null) {
            node.put("loggingLevel", setting.getLoggingLevel());
        }
        node.put("dataTraceEnabled", setting.isDataTraceEnabled());
        node.put("throttlingBurstLimit", setting.getThrottlingBurstLimit());
        node.put("throttlingRateLimit", setting.getThrottlingRateLimit());
        node.put("cachingEnabled", setting.isCachingEnabled());
        node.put("cacheTtlInSeconds", setting.getCacheTtlInSeconds());
        node.put("cacheDataEncrypted", setting.isCacheDataEncrypted());
        node.put("requireAuthorizationForCacheControl", setting.isRequireAuthorizationForCacheControl());
        node.put("unauthorizedCacheControlHeaderStrategy", setting.getUnauthorizedCacheControlHeaderStrategy());
        return node;
    }

    private ObjectNode toAuthorizerNode(io.floci.aws.services.apigateway.model.Authorizer a) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", a.getId());
        node.put("name", a.getName());
        node.put("type", a.getType());
        if (a.getAuthorizerUri() != null) node.put("authorizerUri", a.getAuthorizerUri());
        if (a.getIdentitySource() != null) node.put("identitySource", a.getIdentitySource());
        node.put("authorizerResultTtlInSeconds", Integer.parseInt(a.getAuthorizerResultTtlInSeconds()));
        if (a.getProviderARNs() != null && !a.getProviderARNs().isEmpty()) {
            ArrayNode arns = node.putArray("providerARNs");
            a.getProviderARNs().forEach(arns::add);
        }
        return node;
    }

    private ObjectNode toApiKeyNode(ApiKey k) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", k.getId());
        node.put("name", k.getName());
        node.put("value", k.getValue());
        node.put("enabled", k.isEnabled());
        node.put("createdDate", k.getCreatedDate());
        node.put("lastUpdatedDate", k.getLastUpdatedDate());
        if (k.getCustomerId() != null) {
            node.put("customerId", k.getCustomerId());
        }
        if (k.getDescription() != null) {
            node.put("description", k.getDescription());
        }
        ArrayNode stageKeys = node.putArray("stageKeys");
        if (k.getStageKeys() != null) {
            k.getStageKeys().forEach(stageKeys::add);
        }
        ObjectNode tags = node.putObject("tags");
        if (k.getTags() != null) {
            k.getTags().forEach(tags::put);
        }
        return node;
    }

    /**
     * {@code alwaysTags} writes {@code "tags": {}} for a plan without tags, which GetUsagePlan and
     * UpdateUsagePlan do on API Gateway; CreateUsagePlan and the GetUsagePlans items leave it out.
     */
    private ObjectNode toUsagePlanNode(UsagePlan p, boolean alwaysTags) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", p.getId());
        node.put("name", p.getName());
        if (p.getDescription() != null) {
            node.put("description", p.getDescription());
        }
        // One revision of the stages, throttle and quota, so a concurrent update cannot mix two in a response.
        UsagePlan.Limits limits = p.limits();
        // API Gateway always reports apiStages, as [] for a plan with none.
        ArrayNode stages = node.putArray("apiStages");
        for (UsagePlan.ApiStage stage : limits.apiStages()) {
            ObjectNode stageNode = stages.addObject();
            stageNode.put("apiId", stage.apiId());
            stageNode.put("stage", stage.stage());
            if (stage.throttle() != null) {
                ObjectNode methods = stageNode.putObject("throttle");
                stage.throttle().forEach((method, throttle) -> putThrottle(methods.putObject(method), throttle));
            }
        }
        UsagePlan.Throttle throttle = limits.throttle();
        if (throttle != null) {
            putThrottle(node.putObject("throttle"), throttle);
        }
        UsagePlan.Quota quota = limits.quota();
        if (quota != null) {
            node.putObject("quota")
                    .put("limit", quota.limit())
                    .put("offset", quota.offset())
                    .put("period", quota.period());
        }
        if (alwaysTags || (p.getTags() != null && !p.getTags().isEmpty())) {
            ObjectNode tags = node.putObject("tags");
            if (p.getTags() != null) {
                p.getTags().forEach(tags::put);
            }
        }
        return node;
    }

    private static void putThrottle(ObjectNode node, UsagePlan.Throttle throttle) {
        node.put("burstLimit", throttle.burstLimit());
        node.put("rateLimit", throttle.rateLimit());
    }

    private ObjectNode toUsagePlanKeyNode(UsagePlanKey k) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", k.getId());
        node.put("name", k.getName());
        node.put("type", k.getType());
        node.put("value", k.getValue());
        return node;
    }

    private Map<String, Object> readJsonBody(String body) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            return request;
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    private ObjectNode toV2DomainNode(String region, CustomDomain d) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("domainName", d.getDomainName());
        node.put("domainNameArn", service.domainNameArn(region, d));
        node.put("apiMappingSelectionExpression", "$request.basepath");
        node.put("routingMode", d.getRoutingMode().replace("BASE_PATH_MAPPING", "API_MAPPING"));

        ObjectNode configuration = objectMapper.createObjectNode();
        configuration.put("apiGatewayDomainName", d.getRegionalDomainName());
        configuration.put("hostedZoneId", d.getRegionalHostedZoneId());
        configuration.put("endpointType", d.getEndpointConfigurationType());
        configuration.put("domainNameStatus", d.getDomainNameStatus());
        configuration.put("ipAddressType", "ipv4");
        String certificateArn = ApiGatewayService.v2CertificateArn(d);
        if (certificateArn != null) {
            configuration.put("certificateArn", certificateArn);
        }
        String certificateName = ApiGatewayService.v2CertificateName(d);
        if (certificateName != null) {
            configuration.put("certificateName", certificateName);
        }
        if (d.getSecurityPolicy() != null) {
            configuration.put("securityPolicy", d.getSecurityPolicy());
        }
        node.putArray("domainNameConfigurations").add(configuration);
        if (d.getTags() != null && !d.getTags().isEmpty()) {
            ObjectNode tags = node.putObject("tags");
            d.getTags().forEach(tags::put);
        }
        return node;
    }

    private ObjectNode toApiMappingNode(StoredMapping stored) {
        String storedPath = stored.storedPath();
        BasePathMapping mapping = stored.mapping();
        ObjectNode node = objectMapper.createObjectNode();
        node.put("apiMappingId", stored.apiMappingId());
        node.put("apiId", mapping.getRestApiId());
        node.put("stage", mapping.getStage());
        // v1 stores the root mapping as "(none)"; v2 expresses it as an empty key.
        // The key reported is the one the record is stored under, which is the path it routes on.
        String canonical = ApiGatewayService.canonicalBasePath(storedPath);
        node.put("apiMappingKey", "(none)".equals(canonical) ? "" : canonical);
        return node;
    }

    private ObjectNode toDomainNode(String region, CustomDomain d) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("domainName", d.getDomainName());
        node.put("domainNameArn", service.domainNameArn(region, d));
        if (d.getDomainNameId() != null) node.put("domainNameId", d.getDomainNameId());
        node.put("routingMode", d.getRoutingMode());
        node.put("domainNameStatus", d.getDomainNameStatus());
        node.put("endpointConfigurationType", d.getEndpointConfigurationType());
        node.putObject("endpointConfiguration").putArray("types").add(d.getEndpointConfigurationType());
        if (d.getCertificateName() != null) node.put("certificateName", d.getCertificateName());
        if (d.getCertificateArn() != null) node.put("certificateArn", d.getCertificateArn());
        // An edge-optimized domain reports only its distribution (aws-cli
        // examples/apigateway/create-domain-name.rst, Example 1). The regional name stays stored,
        // since the custom domain filter still routes on it.
        if ("REGIONAL".equals(d.getEndpointConfigurationType())) {
            node.put("regionalDomainName", d.getRegionalDomainName());
            node.put("regionalHostedZoneId", d.getRegionalHostedZoneId());
            if (d.getRegionalCertificateName() != null) {
                node.put("regionalCertificateName", d.getRegionalCertificateName());
            }
            if (d.getRegionalCertificateArn() != null) {
                node.put("regionalCertificateArn", d.getRegionalCertificateArn());
            }
        }
        if (d.getDistributionDomainName() != null) {
            node.put("distributionDomainName", d.getDistributionDomainName());
        }
        if (d.getDistributionHostedZoneId() != null) {
            node.put("distributionHostedZoneId", d.getDistributionHostedZoneId());
        }
        if (d.getSecurityPolicy() != null) {
            node.put("securityPolicy", d.getSecurityPolicy());
        }
        if (d.getTags() != null && !d.getTags().isEmpty()) {
            ObjectNode tags = node.putObject("tags");
            d.getTags().forEach(tags::put);
        }
        return node;
    }

    private ObjectNode toMappingNode(BasePathMapping m) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("basePath", m.getBasePath());
        node.put("restApiId", m.getRestApiId());
        node.put("stage", m.getStage());
        return node;
    }

    private ObjectNode toModelNode(io.floci.aws.services.apigateway.model.Model m) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", m.getId());
        node.put("name", m.getName());
        if (m.getDescription() != null) node.put("description", m.getDescription());
        node.put("contentType", m.getContentType());
        if (m.getSchema() != null) node.put("schema", m.getSchema());
        return node;
    }

    private ObjectNode toGatewayResponseNode(GatewayResponse response) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("responseType", response.getResponseType());
        if (response.getStatusCode() != null) {
            node.put("statusCode", response.getStatusCode());
        }
        ObjectNode parameters = node.putObject("responseParameters");
        response.getResponseParameters().forEach(parameters::put);
        ObjectNode templates = node.putObject("responseTemplates");
        response.getResponseTemplates().forEach(templates::put);
        node.put("defaultResponse", response.isDefaultResponse());
        return node;
    }

    private ObjectNode toRequestValidatorNode(RequestValidator v) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", v.getId());
        node.put("name", v.getName());
        node.put("validateRequestBody", v.isValidateRequestBody());
        node.put("validateRequestParameters", v.isValidateRequestParameters());
        return node;
    }

    private ObjectNode toAccountNode(Account account) {
        ObjectNode node = objectMapper.createObjectNode();
        if (account.getApiKeyVersion() != null) {
            node.put("apiKeyVersion", account.getApiKeyVersion());
        }
        if (account.getCloudwatchRoleArn() != null) {
            node.put("cloudwatchRoleArn", account.getCloudwatchRoleArn());
        }
        if (account.getFeatures() != null) {
            ArrayNode features = node.putArray("features");
            account.getFeatures().forEach(features::add);
        }
        if (account.getThrottleSettings() != null) {
            ObjectNode throttle = node.putObject("throttleSettings");
            if (account.getThrottleSettings().getBurstLimit() != null) {
                throttle.put("burstLimit", account.getThrottleSettings().getBurstLimit());
            }
            if (account.getThrottleSettings().getRateLimit() != null) {
                throttle.put("rateLimit", account.getThrottleSettings().getRateLimit());
            }
        }
        return node;
    }

    private ObjectNode toV2ApiNode(Api api) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("apiId", api.getApiId());
        node.put("name", api.getName());
        node.put("protocolType", api.getProtocolType());
        node.put("apiEndpoint", api.getApiEndpoint());
        node.put("createdDate", Instant.ofEpochMilli(api.getCreatedDate()).toString());
        node.put("disableExecuteApiEndpoint", api.isDisableExecuteApiEndpoint());
        if (api.getRouteSelectionExpression() != null) node.put("routeSelectionExpression", api.getRouteSelectionExpression());
        if (api.getDescription() != null) node.put("description", api.getDescription());
        if (api.getApiKeySelectionExpression() != null) node.put("apiKeySelectionExpression", api.getApiKeySelectionExpression());
        if (api.getVersion() != null) {
            node.put("version", api.getVersion());
        }
        if (api.getWarnings() != null && !api.getWarnings().isEmpty()) {
            ArrayNode warnings = node.putArray("warnings");
            api.getWarnings().forEach(warnings::add);
        }
        if (api.getImportInfo() != null && !api.getImportInfo().isEmpty()) {
            ArrayNode importInfo = node.putArray("importInfo");
            api.getImportInfo().forEach(importInfo::add);
        }
        if (api.getTags() != null && !api.getTags().isEmpty()) {
            ObjectNode tagsNode = objectMapper.createObjectNode();
            api.getTags().forEach(tagsNode::put);
            node.set("tags", tagsNode);
        }
        if (api.getCorsConfiguration() != null) {
            node.set("corsConfiguration", toV2CorsNode(api.getCorsConfiguration()));
        }
        return node;
    }

    private ObjectNode toV2CorsNode(Api.Cors cors) {
        ObjectNode node = objectMapper.createObjectNode();
        if (cors.allowOrigins() != null) {
            ArrayNode arr = node.putArray("allowOrigins");
            cors.allowOrigins().forEach(arr::add);
        }
        if (cors.allowMethods() != null) {
            ArrayNode arr = node.putArray("allowMethods");
            cors.allowMethods().forEach(arr::add);
        }
        if (cors.allowHeaders() != null) {
            ArrayNode arr = node.putArray("allowHeaders");
            cors.allowHeaders().forEach(arr::add);
        }
        if (cors.exposeHeaders() != null) {
            ArrayNode arr = node.putArray("exposeHeaders");
            cors.exposeHeaders().forEach(arr::add);
        }
        if (cors.maxAge() != null) node.put("maxAge", cors.maxAge());
        if (cors.allowCredentials() != null) node.put("allowCredentials", cors.allowCredentials());
        return node;
    }

    private ObjectNode toV2RouteNode(Route r) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("routeId", r.getRouteId());
        node.put("routeKey", r.getRouteKey());
        node.put("authorizationType", r.getAuthorizationType());
        if (r.getAuthorizerId() != null) node.put("authorizerId", r.getAuthorizerId());
        if (r.getAuthorizationScopes() != null && !r.getAuthorizationScopes().isEmpty()) {
            ArrayNode scopes = node.putArray("authorizationScopes");
            r.getAuthorizationScopes().forEach(scopes::add);
        }
        if (r.getTarget() != null) node.put("target", r.getTarget());
        if (r.getRouteResponseSelectionExpression() != null) node.put("routeResponseSelectionExpression", r.getRouteResponseSelectionExpression());
        ApiGatewayV2JsonHandler.putRequestParameters(node, "requestParameters", "required", r);
        return node;
    }

    private ObjectNode toV2IntegrationNode(Integration i) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("integrationId", i.getIntegrationId());
        if (i.getDescription() != null) {
            node.put("description", i.getDescription());
        }
        node.put("integrationType", i.getIntegrationType());
        if (i.getIntegrationSubtype() != null) {
            node.put("integrationSubtype", i.getIntegrationSubtype());
        }
        if (i.getConnectionType() != null) node.put("connectionType", i.getConnectionType());
        if (i.getConnectionId() != null) node.put("connectionId", i.getConnectionId());
        if (i.getPassthroughBehavior() != null) {
            node.put("passthroughBehavior", i.getPassthroughBehavior());
        }
        if (i.getContentHandlingStrategy() != null) {
            node.put("contentHandlingStrategy", i.getContentHandlingStrategy());
        }
        if (i.getTlsConfig() != null) {
            ObjectNode tlsConfig = node.putObject("tlsConfig");
            if (i.getTlsConfig().getServerNameToVerify() != null) {
                tlsConfig.put("serverNameToVerify", i.getTlsConfig().getServerNameToVerify());
            }
        }
        node.put("payloadFormatVersion", i.getPayloadFormatVersion());
        if (i.getCredentialsArn() != null) {
            node.put("credentialsArn", i.getCredentialsArn());
        }
        if (i.getIntegrationUri() != null) node.put("integrationUri", i.getIntegrationUri());
        if (i.getRequestTemplates() != null) {
            ObjectNode requestTemplates = node.putObject("requestTemplates");
            i.getRequestTemplates().forEach(requestTemplates::put);
        }
        if (i.getResponseTemplates() != null) {
            ObjectNode responseTemplates = node.putObject("responseTemplates");
            i.getResponseTemplates().forEach(responseTemplates::put);
        }
        if (i.getRequestParameters() != null) {
            ObjectNode requestParameters = node.putObject("requestParameters");
            i.getRequestParameters().forEach(requestParameters::put);
        }
        if (i.getResponseParameters() != null) {
            node.set("responseParameters", objectMapper.valueToTree(i.getResponseParameters()));
        }
        if (i.getTemplateSelectionExpression() != null) {
            node.put("templateSelectionExpression", i.getTemplateSelectionExpression());
        }
        if (i.getIntegrationMethod() != null) {
            node.put("integrationMethod", i.getIntegrationMethod());
        }
        if (i.getTimeoutInMillis() != 0) {
            node.put("timeoutInMillis", i.getTimeoutInMillis());
        }
        return node;
    }

    private ObjectNode toV2VpcLinkNode(VpcLink v) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("vpcLinkId", v.getVpcLinkId());
        if (v.getName() != null) node.put("name", v.getName());
        if (v.getVpcLinkStatus() != null) node.put("vpcLinkStatus", v.getVpcLinkStatus());
        node.put("vpcLinkVersion", "V2");
        node.put("createdDate", Instant.ofEpochMilli(v.getCreatedDate()).toString());
        if (v.getSubnetIds() != null) {
            ArrayNode subnets = node.putArray("subnetIds");
            v.getSubnetIds().forEach(subnets::add);
        }
        if (v.getSecurityGroupIds() != null) {
            ArrayNode sgs = node.putArray("securityGroupIds");
            v.getSecurityGroupIds().forEach(sgs::add);
        }
        if (v.getTags() != null && !v.getTags().isEmpty()) {
            ObjectNode tagsNode = objectMapper.createObjectNode();
            v.getTags().forEach(tagsNode::put);
            node.set("tags", tagsNode);
        }
        return node;
    }

    private ObjectNode toV2StageNode(Stage s) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("stageName", s.getStageName());
        if (s.getDeploymentId() != null) node.put("deploymentId", s.getDeploymentId());
        node.put("autoDeploy", s.isAutoDeploy());
        node.put("createdDate", Instant.ofEpochMilli(s.getCreatedDate()).toString());
        node.put("lastUpdatedDate", Instant.ofEpochMilli(s.getLastUpdatedDate()).toString());
        if (s.getStageVariables() != null) {
            ObjectNode stageVariables = node.putObject("stageVariables");
            s.getStageVariables().forEach(stageVariables::put);
        }
        if (s.getTags() != null && !s.getTags().isEmpty()) {
            ObjectNode tags = node.putObject("tags");
            s.getTags().forEach(tags::put);
        }
        if (s.getDescription() != null) {
            node.put("description", s.getDescription());
        }
        if (s.getAccessLogSettings() != null) {
            ObjectNode logs = node.putObject("accessLogSettings");
            if (s.getAccessLogSettings().destinationArn() != null) {
                logs.put("destinationArn", s.getAccessLogSettings().destinationArn());
            }
            if (s.getAccessLogSettings().format() != null) {
                logs.put("format", s.getAccessLogSettings().format());
            }
        }
        if (s.getDefaultRouteSettings() != null) {
            node.set("defaultRouteSettings", toV2RouteSettingsNode(s.getDefaultRouteSettings()));
        }
        if (s.getRouteSettings() != null && !s.getRouteSettings().isEmpty()) {
            ObjectNode routeSettings = node.putObject("routeSettings");
            s.getRouteSettings().forEach((k, v) -> routeSettings.set(k, toV2RouteSettingsNode(v)));
        }
        return node;
    }

    private ObjectNode toV2RouteSettingsNode(Stage.RouteSettings rs) {
        ObjectNode node = objectMapper.createObjectNode();
        if (rs.detailedMetricsEnabled() != null) {
            node.put("detailedMetricsEnabled", rs.detailedMetricsEnabled());
        }
        if (rs.dataTraceEnabled() != null) {
            node.put("dataTraceEnabled", rs.dataTraceEnabled());
        }
        if (rs.loggingLevel() != null) {
            node.put("loggingLevel", rs.loggingLevel());
        }
        if (rs.throttlingBurstLimit() != null) {
            node.put("throttlingBurstLimit", rs.throttlingBurstLimit());
        }
        if (rs.throttlingRateLimit() != null) {
            node.put("throttlingRateLimit", rs.throttlingRateLimit());
        }
        return node;
    }

    private ObjectNode toV2DeploymentNode(Deployment d) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("deploymentId", d.getDeploymentId());
        node.put("deploymentStatus", d.getDeploymentStatus());
        if (d.getDescription() != null) node.put("description", d.getDescription());
        node.put("createdDate", Instant.ofEpochMilli(d.getCreatedDate()).toString());
        return node;
    }

    private ObjectNode toV2AuthorizerNode(Authorizer a) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("authorizerId", a.getAuthorizerId());
        node.put("authorizerType", a.getAuthorizerType());
        node.put("name", a.getName());
        if (a.getIdentitySource() != null) {
            ArrayNode idSources = node.putArray("identitySource");
            a.getIdentitySource().forEach(idSources::add);
        }
        if (a.getJwtConfiguration() != null) {
            ObjectNode jwt = node.putObject("jwtConfiguration");
            if (a.getJwtConfiguration().audience() != null) {
                ArrayNode aud = jwt.putArray("audience");
                a.getJwtConfiguration().audience().forEach(aud::add);
            }
            if (a.getJwtConfiguration().issuer() != null) {
                jwt.put("issuer", a.getJwtConfiguration().issuer());
            }
        }
        if (a.getAuthorizerCredentialsArn() != null) {
            node.put("authorizerCredentialsArn", a.getAuthorizerCredentialsArn());
        }
        if (a.getAuthorizerUri() != null) {
            node.put("authorizerUri", a.getAuthorizerUri());
        }
        if (a.getAuthorizerPayloadFormatVersion() != null) {
            node.put("authorizerPayloadFormatVersion", a.getAuthorizerPayloadFormatVersion());
        }
        if (a.getAuthorizerResultTtlInSeconds() != null) {
            node.put("authorizerResultTtlInSeconds", a.getAuthorizerResultTtlInSeconds());
        }
        if (a.getEnableSimpleResponses() != null) {
            node.put("enableSimpleResponses", a.getEnableSimpleResponses());
        }
        return node;
    }

    private ObjectNode toV2RouteResponseNode(RouteResponse rr) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("routeResponseId", rr.getRouteResponseId());
        node.put("routeResponseKey", rr.getRouteResponseKey());
        if (rr.getRouteId() != null) node.put("routeId", rr.getRouteId());
        if (rr.getModelSelectionExpression() != null) node.put("modelSelectionExpression", rr.getModelSelectionExpression());
        if (rr.getResponseModels() != null) {
            ObjectNode models = objectMapper.createObjectNode();
            rr.getResponseModels().forEach(models::put);
            node.set("responseModels", models);
        }
        if (rr.getResponseParameters() != null) {
            ObjectNode params = objectMapper.createObjectNode();
            rr.getResponseParameters().forEach(params::put);
            node.set("responseParameters", params);
        }
        return node;
    }

    private ObjectNode toV2IntegrationResponseNode(IntegrationResponse ir) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("integrationResponseId", ir.getIntegrationResponseId());
        node.put("integrationResponseKey", ir.getIntegrationResponseKey());
        if (ir.getIntegrationId() != null) node.put("integrationId", ir.getIntegrationId());
        if (ir.getContentHandlingStrategy() != null) node.put("contentHandlingStrategy", ir.getContentHandlingStrategy());
        if (ir.getTemplateSelectionExpression() != null) node.put("templateSelectionExpression", ir.getTemplateSelectionExpression());
        if (ir.getResponseTemplates() != null) {
            ObjectNode templates = objectMapper.createObjectNode();
            ir.getResponseTemplates().forEach(templates::put);
            node.set("responseTemplates", templates);
        }
        if (ir.getResponseParameters() != null) {
            ObjectNode params = objectMapper.createObjectNode();
            ir.getResponseParameters().forEach(params::put);
            node.set("responseParameters", params);
        }
        return node;
    }

    private ObjectNode toV2ModelNode(Model m) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("modelId", m.getModelId());
        node.put("name", m.getName());
        if (m.getSchema() != null)      node.put("schema", m.getSchema());
        if (m.getDescription() != null) node.put("description", m.getDescription());
        if (m.getContentType() != null) node.put("contentType", m.getContentType());
        return node;
    }

}

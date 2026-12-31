package io.floci.aws.services.appsync;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appsync.model.ApiAssociation;
import io.floci.aws.services.appsync.model.ApiKey;
import io.floci.aws.services.appsync.model.AppSyncType;
import io.floci.aws.services.appsync.model.ChannelNamespace;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DomainName;
import io.floci.aws.services.appsync.model.FunctionConfiguration;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.services.appsync.model.Resolver;
import io.floci.aws.services.appsync.model.SourceApiAssociation;
import io.floci.aws.services.appsync.model.SourceApiAssociationSummary;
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
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AppSyncController {
    private static final Logger LOG = Logger.getLogger(AppSyncController.class);

    private final AppSyncService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AppSyncController(AppSyncService service,
                              RegionResolver regionResolver,
                              ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    // ──────────────────────────── GraphQL API ────────────────────────────

    @POST
    @Path("/v1/apis")
    public Response createGraphqlApi(String body) throws IOException {
        String region = regionResolver.getRegion();
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        GraphqlApi api = service.createGraphqlApi(request, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("graphqlApi", objectMapper.valueToTree(api));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}")
    public Response getGraphqlApi(@PathParam("apiId") String apiId) {
        GraphqlApi api = service.getGraphqlApi(apiId);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("graphqlApi", objectMapper.valueToTree(api));
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/apis/{apiId}")
    public Response updateGraphqlApi(@PathParam("apiId") String apiId,
                                      String body) throws IOException {
        String region = regionResolver.getRegion();
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        GraphqlApi api = service.updateGraphqlApi(apiId, request, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("graphqlApi", objectMapper.valueToTree(api));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/apis/{apiId}")
    public Response deleteGraphqlApi(@PathParam("apiId") String apiId) {
        service.deleteGraphqlApi(apiId);
        return Response.noContent().build();
    }

    @GET
    @Path("/v1/apis")
    public Response listGraphqlApis(@QueryParam("maxResults") Integer maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<GraphqlApi> page = service.listGraphqlApis(maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("graphqlApis");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── Schema ────────────────────────────

    @POST
    @Path("/v1/apis/{apiId}/schemacreation")
    public Response startSchemaCreation(@PathParam("apiId") String apiId, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        String definition = (String) request.get("definition");
        if (definition != null) {
            try {
                definition = new String(Base64.getDecoder().decode(definition), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                // Not base64, use as-is
            }
        }
        return Response.ok(service.startSchemaCreation(apiId, definition)).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/schemacreation")
    public Response getSchemaCreationStatus(@PathParam("apiId") String apiId) {
        return Response.ok(service.getSchemaCreationStatus(apiId)).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/schema")
    public Response getIntrospectionSchema(@PathParam("apiId") String apiId,
                                           @QueryParam("format") String format) {
        String schema = service.getIntrospectionSchema(apiId);
        // The schema is the HTTP payload of GetIntrospectionSchema, not a member of a JSON document.
        if ("SDL".equals(format)) {
            return Response.ok(schema.getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_OCTET_STREAM).build();
        }
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode schemaNode = objectMapper.createObjectNode();
        schemaNode.put("definition", schema);
        root.set("schema", schemaNode);
        return Response.ok(root).build();
    }

    // ──────────────────────────── Data Sources ────────────────────────────

    @POST
    @Path("/v1/apis/{apiId}/datasources")
    public Response createDataSource(@PathParam("apiId") String apiId,
                                      String body) throws IOException {
        String region = regionResolver.getRegion();
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        DataSource ds = service.createDataSource(apiId, request, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("dataSource", objectMapper.valueToTree(ds));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/datasources/{name}")
    public Response getDataSource(@PathParam("apiId") String apiId, @PathParam("name") String name) {
        DataSource ds = service.getDataSource(apiId, name);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("dataSource", objectMapper.valueToTree(ds));
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/apis/{apiId}/datasources/{name}")
    public Response updateDataSource(@PathParam("apiId") String apiId,
                                      @PathParam("name") String name,
                                      String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        DataSource ds = service.updateDataSource(apiId, name, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("dataSource", objectMapper.valueToTree(ds));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/apis/{apiId}/datasources/{name}")
    public Response deleteDataSource(@PathParam("apiId") String apiId,
                                      @PathParam("name") String name) {
        service.deleteDataSource(apiId, name);
        return Response.noContent().build();
    }

    @GET
    @Path("/v1/apis/{apiId}/datasources")
    public Response listDataSources(@PathParam("apiId") String apiId,
                                    @QueryParam("maxResults") Integer maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<DataSource> page = service.listDataSources(apiId, maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("dataSources");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── Resolvers ────────────────────────────

    @POST
    @Path("/v1/apis/{apiId}/types/{typeName}/resolvers")
    public Response createResolver(@PathParam("apiId") String apiId,
                                    @PathParam("typeName") String typeName,
                                    String body) throws IOException {
        String region = regionResolver.getRegion();
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        request.put("typeName", typeName);
        Resolver resolver = service.createResolver(apiId, request, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("resolver", objectMapper.valueToTree(resolver));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/types/{typeName}/resolvers")
    public Response listResolversByType(@PathParam("apiId") String apiId,
                                        @PathParam("typeName") String typeName,
                                        @QueryParam("maxResults") Integer maxResults,
                                        @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<Resolver> page = service.listResolversByType(apiId, typeName, maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("resolvers");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/types/{typeName}/resolvers/{fieldName}")
    public Response getResolver(@PathParam("apiId") String apiId,
                                @PathParam("typeName") String typeName,
                                @PathParam("fieldName") String fieldName) {
        Resolver resolver = service.getResolver(apiId, typeName, fieldName);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("resolver", objectMapper.valueToTree(resolver));
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/apis/{apiId}/types/{typeName}/resolvers/{fieldName}")
    public Response updateResolver(@PathParam("apiId") String apiId,
                                    @PathParam("typeName") String typeName,
                                    @PathParam("fieldName") String fieldName,
                                    String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        Resolver resolver = service.updateResolver(apiId, typeName, fieldName, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("resolver", objectMapper.valueToTree(resolver));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/apis/{apiId}/types/{typeName}/resolvers/{fieldName}")
    public Response deleteResolver(@PathParam("apiId") String apiId,
                                    @PathParam("typeName") String typeName,
                                    @PathParam("fieldName") String fieldName) {
        service.deleteResolver(apiId, typeName, fieldName);
        return Response.noContent().build();
    }

    @GET
    @Path("/v1/apis/{apiId}/functions/{functionId}/resolvers")
    public Response listResolversByFunction(@PathParam("apiId") String apiId,
                                            @PathParam("functionId") String functionId,
                                            @QueryParam("maxResults") Integer maxResults,
                                            @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<Resolver> page = service.listResolversByFunction(apiId, functionId, maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("resolvers");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── Functions ────────────────────────────

    @POST
    @Path("/v1/apis/{apiId}/functions")
    public Response createFunction(@PathParam("apiId") String apiId, String body) throws IOException {
        String region = regionResolver.getRegion();
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        FunctionConfiguration fn = service.createFunction(apiId, request, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("functionConfiguration", objectMapper.valueToTree(fn));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/functions/{functionId}")
    public Response getFunction(@PathParam("apiId") String apiId, @PathParam("functionId") String functionId) {
        FunctionConfiguration fn = service.getFunction(apiId, functionId);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("functionConfiguration", objectMapper.valueToTree(fn));
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/apis/{apiId}/functions/{functionId}")
    public Response updateFunction(@PathParam("apiId") String apiId,
                                   @PathParam("functionId") String functionId,
                                   String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        FunctionConfiguration fn = service.updateFunction(apiId, functionId, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("functionConfiguration", objectMapper.valueToTree(fn));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/apis/{apiId}/functions/{functionId}")
    public Response deleteFunction(@PathParam("apiId") String apiId,
                                   @PathParam("functionId") String functionId) {
        service.deleteFunction(apiId, functionId);
        return Response.noContent().build();
    }

    @GET
    @Path("/v1/apis/{apiId}/functions")
    public Response listFunctions(@PathParam("apiId") String apiId,
                                  @QueryParam("maxResults") Integer maxResults,
                                  @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<FunctionConfiguration> page = service.listFunctions(apiId, maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("functions");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── Types ────────────────────────────

    @POST
    @Path("/v1/apis/{apiId}/types")
    public Response createType(@PathParam("apiId") String apiId, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        AppSyncType type = service.createType(apiId, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("type", objectMapper.valueToTree(type));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/types/{typeName}")
    public Response getType(@PathParam("apiId") String apiId, @PathParam("typeName") String typeName,
                            @QueryParam("format") String format) {
        AppSyncType type = service.getType(apiId, typeName, format);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("type", objectMapper.valueToTree(type));
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/apis/{apiId}/types/{typeName}")
    public Response updateType(@PathParam("apiId") String apiId,
                               @PathParam("typeName") String typeName,
                               String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        AppSyncType type = service.updateType(apiId, typeName, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("type", objectMapper.valueToTree(type));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/apis/{apiId}/types/{typeName}")
    public Response deleteType(@PathParam("apiId") String apiId,
                               @PathParam("typeName") String typeName) {
        service.deleteType(apiId, typeName);
        return Response.noContent().build();
    }

    @GET
    @Path("/v1/apis/{apiId}/types")
    public Response listTypes(@PathParam("apiId") String apiId,
                              @QueryParam("format") String format,
                              @QueryParam("maxResults") Integer maxResults,
                              @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<AppSyncType> page = service.listTypes(apiId, maxResults, nextToken, format);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("types");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── API Keys ────────────────────────────

    @POST
    @Path("/v1/apis/{apiId}/apikeys")
    public Response createApiKey(@PathParam("apiId") String apiId, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        ApiKey key = service.createApiKey(apiId, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("apiKey", objectMapper.valueToTree(key));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/apikeys")
    public Response listApiKeys(@PathParam("apiId") String apiId,
                                @QueryParam("maxResults") Integer maxResults,
                                @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<ApiKey> page = service.listApiKeys(apiId, maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("apiKeys");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/apis/{apiId}/apikeys/{keyId}")
    public Response updateApiKey(@PathParam("apiId") String apiId,
                                 @PathParam("keyId") String keyId,
                                 String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        ApiKey key = service.updateApiKey(apiId, keyId, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("apiKey", objectMapper.valueToTree(key));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/apis/{apiId}/apikeys/{keyId}")
    public Response deleteApiKey(@PathParam("apiId") String apiId, @PathParam("keyId") String keyId) {
        service.deleteApiKey(apiId, keyId);
        return Response.noContent().build();
    }

    // Tags moved to AppSyncTagHandler: MSK shares the /v1/tags/{arn} path, so it is served by
    // the ARN-dispatching V1TagsController now.

    // ──────────────────────────── Environment Variables ────────────────────────────

    @GET
    @Path("/v1/apis/{apiId}/environmentVariables")
    public Response getEnvironmentVariables(@PathParam("apiId") String apiId) {
        Map<String, String> envVars = service.getEnvironmentVariables(apiId);
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode envNode = root.putObject("environmentVariables");
        envVars.forEach(envNode::put);
        return Response.ok(root).build();
    }

    @PUT
    @Path("/v1/apis/{apiId}/environmentVariables")
    public Response putEnvironmentVariables(@PathParam("apiId") String apiId,
                                            String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        @SuppressWarnings("unchecked")
        Map<String, String> envVars = (Map<String, String>) request.get("environmentVariables");
        if (envVars == null) {
            envVars = Map.of();
        }
        Map<String, String> result = service.putEnvironmentVariables(apiId, envVars);
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode envNode = root.putObject("environmentVariables");
        result.forEach(envNode::put);
        return Response.ok(root).build();
    }

    // ──────────────────────────── Domain Names ────────────────────────────

    @POST
    @Path("/v1/domainnames")
    public Response createDomainName(String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        DomainName dn = service.createDomainName(request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("domainNameConfig", objectMapper.valueToTree(dn));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/domainnames/{domainName}")
    public Response getDomainName(@PathParam("domainName") String domainName) {
        DomainName dn = service.getDomainName(domainName);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("domainNameConfig", objectMapper.valueToTree(dn));
        return Response.ok(root).build();
    }

    @GET
    @Path("/v1/domainnames")
    public Response listDomainNames(@QueryParam("maxResults") Integer maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<DomainName> page = service.listDomainNames(maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("domainNameConfigs");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/domainnames/{domainName}")
    public Response updateDomainName(@PathParam("domainName") String domainName,
                                      String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        DomainName dn = service.updateDomainName(domainName, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("domainNameConfig", objectMapper.valueToTree(dn));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/domainnames/{domainName}")
    public Response deleteDomainName(@PathParam("domainName") String domainName) {
        service.deleteDomainName(domainName);
        return Response.noContent().build();
    }

    @POST
    @Path("/v1/domainnames/{domainName}/apiassociation")
    public Response associateApi(@PathParam("domainName") String domainName, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        String apiId = (String) request.get("apiId");
        ApiAssociation assoc = service.associateApi(domainName, apiId);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("apiAssociation", objectMapper.valueToTree(assoc));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/domainnames/{domainName}/apiassociation")
    public Response getApiAssociation(@PathParam("domainName") String domainName) {
        ApiAssociation assoc = service.getApiAssociation(domainName);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("apiAssociation", objectMapper.valueToTree(assoc));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/domainnames/{domainName}/apiassociation")
    public Response disassociateApi(@PathParam("domainName") String domainName) {
        service.disassociateApi(domainName);
        return Response.noContent().build();
    }

    // ──────────────────────────── Channel Namespaces ────────────────────────────

    @POST
    @Path("/v2/apis/{apiId}/channelNamespaces")
    public Response createChannelNamespace(@PathParam("apiId") String apiId, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        ChannelNamespace ns = service.createChannelNamespace(apiId, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("channelNamespace", objectMapper.valueToTree(ns));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v2/apis/{apiId}/channelNamespaces/{name}")
    public Response getChannelNamespace(@PathParam("apiId") String apiId, @PathParam("name") String name) {
        ChannelNamespace ns = service.getChannelNamespace(apiId, name);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("channelNamespace", objectMapper.valueToTree(ns));
        return Response.ok(root).build();
    }

    @POST
    @Path("/v2/apis/{apiId}/channelNamespaces/{name}")
    public Response updateChannelNamespace(@PathParam("apiId") String apiId,
                                            @PathParam("name") String name,
                                            String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        ChannelNamespace ns = service.updateChannelNamespace(apiId, name, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("channelNamespace", objectMapper.valueToTree(ns));
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v2/apis/{apiId}/channelNamespaces/{name}")
    public Response deleteChannelNamespace(@PathParam("apiId") String apiId, @PathParam("name") String name) {
        service.deleteChannelNamespace(apiId, name);
        return Response.noContent().build();
    }

    @GET
    @Path("/v2/apis/{apiId}/channelNamespaces")
    public Response listChannelNamespaces(@PathParam("apiId") String apiId,
                                          @QueryParam("maxResults") Integer maxResults,
                                          @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<ChannelNamespace> page = service.listChannelNamespaces(apiId, maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("channelNamespaces");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── Merged API Associations ─────────────────

    @POST
    @Path("/v1/sourceApis/{sourceApiIdentifier}/mergedApiAssociations")
    public Response associateMergedGraphqlApi(@PathParam("sourceApiIdentifier") String sourceApiIdentifier,
                                                String body) throws IOException {
        String region = regionResolver.getRegion();
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        SourceApiAssociation assoc = service.createMergedApiAssociation(sourceApiIdentifier, request, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("sourceApiAssociation", objectMapper.valueToTree(assoc));
        return Response.status(200).entity(root).build();
    }

    @POST
    @Path("/v1/mergedApis/{mergedApiIdentifier}/sourceApiAssociations")
    public Response associateSourceGraphqlApi(@PathParam("mergedApiIdentifier") String mergedApiIdentifier,
                                                String body) throws IOException {
        String region = regionResolver.getRegion();
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        SourceApiAssociation assoc = service.createSourceApiAssociation(mergedApiIdentifier, request, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("sourceApiAssociation", objectMapper.valueToTree(assoc));
        return Response.status(200).entity(root).build();
    }

    @GET
    @Path("/v1/mergedApis/{mergedApiIdentifier}/sourceApiAssociations/{associationId}")
    public Response getSourceApiAssociation(@PathParam("mergedApiIdentifier") String mergedApiIdentifier,
                                             @PathParam("associationId") String associationId) {
        SourceApiAssociation assoc = service.getSourceApiAssociation(mergedApiIdentifier, associationId);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("sourceApiAssociation", objectMapper.valueToTree(assoc));
        return Response.ok(root).build();
    }

    @POST
    @Path("/v1/mergedApis/{mergedApiIdentifier}/sourceApiAssociations/{associationId}")
    public Response updateSourceApiAssociation(@PathParam("mergedApiIdentifier") String mergedApiIdentifier,
                                                @PathParam("associationId") String associationId,
                                                String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        SourceApiAssociation assoc = service.updateSourceApiAssociation(mergedApiIdentifier, associationId, request);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("sourceApiAssociation", objectMapper.valueToTree(assoc));
        return Response.ok(root).build();
    }

    @GET
    @Path("/v1/apis/{apiId}/sourceApiAssociations")
    public Response listSourceApiAssociations(@PathParam("apiId") String apiId,
                                               @QueryParam("maxResults") Integer maxResults,
                                               @QueryParam("nextToken") String nextToken) {
        AppSyncService.Page<SourceApiAssociationSummary> page = service.listSourceApiAssociations(apiId, maxResults, nextToken);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("sourceApiAssociationSummaries");
        page.items().forEach(items::addPOJO);
        if (page.nextToken() != null) {
            root.put("nextToken", page.nextToken());
        } else {
            root.putNull("nextToken");
        }
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/mergedApis/{mergedApiIdentifier}/sourceApiAssociations/{associationId}")
    public Response disassociateSourceGraphqlApi(@PathParam("mergedApiIdentifier") String mergedApiIdentifier,
                                                    @PathParam("associationId") String associationId) {
        service.deleteSourceApiAssociation(mergedApiIdentifier, associationId);
        ObjectNode root = objectMapper.createObjectNode();
        root.put("sourceApiAssociationStatus", "DELETION_SCHEDULED");
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/v1/sourceApis/{sourceApiIdentifier}/mergedApiAssociations/{associationId}")
    public Response disassociateMergedGraphqlApi(@PathParam("sourceApiIdentifier") String sourceApiIdentifier,
                                                    @PathParam("associationId") String associationId) {
        SourceApiAssociation assoc = service.deleteMergedApiAssociation(sourceApiIdentifier, associationId);
        ObjectNode root = objectMapper.createObjectNode();
        root.put("sourceApiAssociationStatus", assoc.getSourceApiAssociationStatus());
        return Response.ok(root).build();
    }
}

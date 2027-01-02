package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2OpenApiImporter;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Deployment;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.VpcLink;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for the six {@code AWS::ApiGatewayV2::*} types (HTTP and WebSocket
 * APIs). They are one coupled family over {@link ApiGatewayV2Service}: an authorizer, route,
 * integration, stage and deployment all belong to an api, and the api's OpenAPI {@code Body}
 * materializes routes, integrations and authorizers of its own. {@code Ref} returns the api id for
 * an Api and the id component for each child type. Deleting the Api cascades to its children, and of
 * the child types only the Authorizer and the Stage have a delete of their own, at the api id kept as
 * a create-time attribute.
 */
@ApplicationScoped
public class ApiGatewayV2CfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(ApiGatewayV2CfnProvisioner.class);

    private static final String API = "AWS::ApiGatewayV2::Api";
    private static final String AUTHORIZER = "AWS::ApiGatewayV2::Authorizer";
    private static final String ROUTE = "AWS::ApiGatewayV2::Route";
    private static final String INTEGRATION = "AWS::ApiGatewayV2::Integration";
    private static final String STAGE = "AWS::ApiGatewayV2::Stage";
    private static final String DEPLOYMENT = "AWS::ApiGatewayV2::Deployment";
    private static final String VPC_LINK = "AWS::ApiGatewayV2::VpcLink";

    private static final String AUTHORIZER_SNAPSHOT = CfnRollback.API_GATEWAY_V2_AUTHORIZER_UPDATE_SNAPSHOT_ATTR;
    private static final String BODY_ROUTE_IDS_ATTR = "__FlociApiGatewayV2BodyRouteIds";
    private static final String BODY_INTEGRATION_IDS_ATTR = "__FlociApiGatewayV2BodyIntegrationIds";
    private static final String BODY_AUTHORIZER_IDS_ATTR = "__FlociApiGatewayV2BodyAuthorizerIds";
    /** The api id of each stage a Stage resource has had, by stage name: the name alone does not find a stage. */
    private static final String STAGE_APIS_ATTR = "__FlociApiGatewayV2StageApis";

    private final ApiGatewayV2Service apiGatewayV2Service;
    private final S3Service s3Service;
    private final ObjectMapper objectMapper;

    @Inject
    public ApiGatewayV2CfnProvisioner(ApiGatewayV2Service apiGatewayV2Service, S3Service s3Service,
                                      ObjectMapper objectMapper) {
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.s3Service = s3Service;
        this.objectMapper = objectMapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(API, AUTHORIZER, ROUTE, INTEGRATION, STAGE, DEPLOYMENT, VPC_LINK);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case API -> provisionApi(r, props, ctx);
            case AUTHORIZER -> provisionAuthorizer(r, props, ctx);
            case ROUTE -> provisionRoute(r, props, ctx);
            case INTEGRATION -> provisionIntegration(r, props, ctx);
            case STAGE -> provisionStage(r, props, ctx);
            case DEPLOYMENT -> provisionDeployment(r, props, ctx);
            case VPC_LINK -> provisionVpcLink(r, props, ctx);
            default -> throw new IllegalStateException("Unhandled type: " + r.getResourceType());
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        switch (resource.getResourceType()) {
            case API -> deleteApi(region, resource.getPhysicalId());
            case AUTHORIZER -> {
                // Deleting an authorizer needs the api id (a create-time attribute) as well as the
                // authorizer id (the physical id), which the id-only delete path cannot supply.
                String apiId = resource.getAttributes().get("ApiId");
                if (apiId != null && !apiId.isBlank()) {
                    try {
                        apiGatewayV2Service.deleteAuthorizer(region, apiId, resource.getPhysicalId());
                    } catch (RuntimeException e) {
                        LOG.debugv("Error deleting authorizer {0}: {1}",
                                resource.getPhysicalId(), e.getMessage());
                    }
                }
            }
            case STAGE -> deleteStage(resource, resource.getPhysicalId(), region);
            case VPC_LINK -> delete(VPC_LINK, resource.getPhysicalId(), region);
            default -> {
                // Route, Integration and Deployment are removed when their Api is deleted.
            }
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (VPC_LINK.equals(resourceType) && physicalId != null && !physicalId.isBlank()) {
            CfnDeletes.safeDelete("API Gateway V2 VPC link", physicalId,
                    () -> apiGatewayV2Service.deleteVpcLink(region, physicalId), "NotFoundException");
        }
    }

    /**
     * Deletes an api, and with it every child, tolerating one already gone: removed out of band, or
     * deleted by a provision whose Body failed before the update rollback deletes the resource again.
     */
    private void deleteApi(String region, String apiId) {
        CfnDeletes.safeDelete("API Gateway V2 API", apiId, () -> apiGatewayV2Service.deleteApi(region, apiId),
                "NotFoundException");
    }

    /** Deletes what a replacement left over: the old entity after the update, or the new one after its rollback. */
    private void deleteReplaced(StackResource resource, String resourceType, String physicalId, String region) {
        if (STAGE.equals(resourceType)) {
            deleteStage(resource, physicalId, region);
        } else {
            delete(resourceType, physicalId, region);
        }
    }

    /**
     * Deletes a stage on the api recorded for it, tolerating one already gone, as when its api was
     * deleted first. One deployed before its api was recorded is left for the api's own delete.
     */
    private void deleteStage(StackResource resource, String physicalId, String region) {
        String apiId = textOrNull(stageApis(resource), physicalId);
        if (apiId == null) {
            LOG.warnv("No API is recorded for stage {0} of {1}, so it is not deleted",
                    physicalId, resource.getLogicalId());
            return;
        }
        CfnDeletes.safeDelete("API Gateway V2 stage", physicalId,
                () -> apiGatewayV2Service.deleteStage(region, apiId, physicalId), "NotFoundException");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource,
                (type, physicalId, region) -> deleteReplaced(resource, type, physicalId, region));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(AUTHORIZER_SNAPSHOT);
        resource.getAttributes().remove(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource,
                (type, physicalId, region) -> deleteReplaced(resource, type, physicalId, region))) {
            return true;
        }
        if (AUTHORIZER.equals(resource.getResourceType())) {
            return rollbackAuthorizerUpdate(resource);
        }
        if (VPC_LINK.equals(resource.getResourceType())) {
            return rollbackVpcLinkUpdate(resource);
        }
        if (INTEGRATION.equals(resource.getResourceType())) {
            return rollbackIntegrationConnection(resource);
        }
        return false;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        if (AUTHORIZER.equals(previous.getResourceType())) {
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, AUTHORIZER_SNAPSHOT);
            return;
        }
        // Only the Api carries body-generated sub-resource ids; keep any the failed attempt created
        // so the restored resource still owns them for the next cleanup or stack delete.
        if (!API.equals(previous.getResourceType())) {
            return;
        }
        retainBodyResourceIds(previous, BODY_ROUTE_IDS_ATTR, bodyResourceIds(attempted, BODY_ROUTE_IDS_ATTR));
        retainBodyResourceIds(previous, BODY_INTEGRATION_IDS_ATTR,
                bodyResourceIds(attempted, BODY_INTEGRATION_IDS_ATTR));
        retainBodyResourceIds(previous, BODY_AUTHORIZER_IDS_ATTR,
                bodyResourceIds(attempted, BODY_AUTHORIZER_IDS_ATTR));
    }

    // ── Api ──────────────────────────────────────────────────────────────────

    private void provisionApi(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            name = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }
        Map<String, Object> req = new HashMap<>();
        req.put("name", name);
        req.put("protocolType", ctx.resolveOrDefault(props, "ProtocolType", "HTTP"));
        req.put("routeSelectionExpression", ctx.resolveOptional(props, "RouteSelectionExpression"));
        req.put("description", ctx.resolveOptional(props, "Description"));
        req.put("apiKeySelectionExpression", ctx.resolveOptional(props, "ApiKeySelectionExpression"));

        Map<String, String> tags = parseTags(props != null ? props.get("Tags") : null, engine);
        if (!tags.isEmpty()) {
            req.put("tags", tags);
        }
        Map<String, Object> cors = parseCors(props != null ? props.get("CorsConfiguration") : null, engine);
        if (cors != null) {
            req.put("corsConfiguration", cors);
        }

        // Read before anything changes, so a document that cannot be read leaves the API as it was.
        JsonNode body = OpenApiDocuments.resolve(props, engine, s3Service, objectMapper);

        boolean created = !ctx.isUpdate();
        Api api;
        if (created) {
            api = apiGatewayV2Service.createApi(region, req);
        } else {
            api = apiGatewayV2Service.updateApi(region, ctx.priorPhysicalId(), req);
        }
        r.setPhysicalId(api.getApiId());
        r.getAttributes().put("ApiId", api.getApiId());
        r.getAttributes().put("ApiEndpoint", api.getApiEndpoint());
        // The ARN prefix a Lambda permission's SourceArn is built from; AWS returns
        // arn:<partition>:execute-api:<region>:<account>:<apiId> for this attribute.
        r.getAttributes().put("ExecuteApiArn",
                AwsArnUtils.Arn.of("execute-api", region, ctx.accountId(), api.getApiId()).toString());
        // A Body that cannot be materialized fails the provision after the API exists. Its own
        // rollback has already removed what it generated, or kept the ids of what it could not, and
        // on a kept API put back the routes, integrations and authorizers it replaced; what
        // UpdateApi changed stays. An API this provision created is then deleted too, with every
        // child it still has, or left marked for the stack's rollback when that delete fails.
        CfnRollback.guarded(r, ctx, created,
                () -> deleteApi(region, api.getApiId()),
                () -> { },
                () -> reconcileBodyRoutes(r, region, api.getApiId(), body));
    }

    /**
     * Reconciles the routes, integrations and authorizers materialized from an ApiGatewayV2 OpenAPI
     * body, {@code null} when the resource declares none. Only ids stored on this resource are
     * removed, so separately declared V2 resources stay outside this generated-resource lifecycle.
     */
    private void reconcileBodyRoutes(StackResource r, String region, String apiId, JsonNode body) {
        BodyResourceState previous = null;
        try {
            previous = snapshotBodyResources(r, region, apiId);
            // API Gateway requires route keys to be unique. Remove only the tracked body-generated
            // resources before creating their replacements; rollback restores this snapshot.
            deleteBodyResources(r, region, apiId);
        } catch (RuntimeException e) {
            rollbackBodyReplacement(r, region, apiId, new BodyResources(List.of(), List.of(), List.of()),
                    previous, e);
            throw e;
        }

        if (body == null) {
            return;
        }

        BodyResources replacement;
        try {
            replacement = materializeBodyRoutes(region, apiId, body);
        } catch (BodyMaterializationException e) {
            rollbackBodyReplacement(r, region, apiId, e.resources(), previous, e);
            throw e;
        } catch (RuntimeException e) {
            // materializeBodyRoutes already removed its partial replacement.
            rollbackBodyReplacement(r, region, apiId, new BodyResources(List.of(), List.of(), List.of()),
                    previous, e);
            throw e;
        }
        storeBodyResourceIds(r, BODY_ROUTE_IDS_ATTR, replacement.routeIds());
        storeBodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR, replacement.integrationIds());
        storeBodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR, replacement.authorizerIds());
    }

    /**
     * CloudFormation's ApiGatewayV2 {@code Body} is an OpenAPI document. Materialize each declared
     * HTTP operation as the route API Gateway V2 serves, including its OpenAPI security requirement
     * and a route target when it declares an integration extension.
     */
    private BodyResources materializeBodyRoutes(String region, String apiId, JsonNode body) {
        List<String> routeIds = new ArrayList<>();
        List<String> integrationIds = new ArrayList<>();
        List<String> authorizerIds = new ArrayList<>();
        try {
            Map<String, OpenApiAuthorizerBinding> authorizers = materializeBodyAuthorizers(
                    region, apiId, body, authorizerIds);
            JsonNode paths = body.path("paths");
            if (!paths.isObject()) {
                return new BodyResources(routeIds, integrationIds, authorizerIds);
            }

            Iterator<Map.Entry<String, JsonNode>> pathEntries = paths.properties().iterator();
            while (pathEntries.hasNext()) {
                Map.Entry<String, JsonNode> pathEntry = pathEntries.next();
                if (!pathEntry.getValue().isObject()) {
                    continue;
                }
                Iterator<Map.Entry<String, JsonNode>> operations = pathEntry.getValue().properties().iterator();
                while (operations.hasNext()) {
                    Map.Entry<String, JsonNode> operation = operations.next();
                    String method = operation.getKey();
                    if (!isHttpApiOperation(method) || !operation.getValue().isObject()) {
                        continue;
                    }

                    Map<String, Object> routeRequest = new HashMap<>();
                    routeRequest.put("routeKey", openApiRouteKey(method, pathEntry.getKey()));
                    applyOpenApiRouteSecurity(body, operation.getValue(), pathEntry.getKey(), method,
                            authorizers, routeRequest);
                    JsonNode integration = operation.getValue().path("x-amazon-apigateway-integration");
                    if (integration.isObject()) {
                        String integrationType = textOrNull(integration, "type");
                        if (integrationType != null && !integrationType.isBlank()) {
                            Map<String, Object> integrationRequest = new HashMap<>();
                            integrationRequest.put("integrationType", integrationType.toUpperCase(Locale.ROOT));
                            putOpenApiIntegrationValue(integrationRequest, "integrationUri", integration, "uri");
                            putOpenApiIntegrationValue(integrationRequest, "credentialsArn", integration, "credentials");
                            putOpenApiIntegrationValue(integrationRequest, "integrationMethod", integration,
                                    "httpMethod");
                            putOpenApiIntegrationValue(integrationRequest, "payloadFormatVersion", integration,
                                    "payloadFormatVersion");
                            putOpenApiIntegrationValue(integrationRequest, "integrationSubtype", integration,
                                    "integrationSubtype");
                            JsonNode requestParameters = integration.path("requestParameters");
                            if (requestParameters.isObject() && !requestParameters.isEmpty()) {
                                integrationRequest.put("requestParameters",
                                        ApiGatewayV2OpenApiImporter.stringValues(
                                                objectMapper.convertValue(requestParameters,
                                                        new TypeReference<Map<String, Object>>() {})));
                            }
                            JsonNode responseParameters = integration.path("responseParameters");
                            if (!responseParameters.isMissingNode() && !responseParameters.isNull()) {
                                integrationRequest.put("responseParameters",
                                        objectMapper.convertValue(responseParameters, Object.class));
                            }
                            Integration createdIntegration = apiGatewayV2Service.createIntegration(region, apiId,
                                    integrationRequest);
                            integrationIds.add(createdIntegration.getIntegrationId());
                            routeRequest.put("target", "integrations/" + createdIntegration.getIntegrationId());
                        }
                    }
                    Route createdRoute = apiGatewayV2Service.createRoute(region, apiId, routeRequest);
                    routeIds.add(createdRoute.getRouteId());
                }
            }
            return new BodyResources(routeIds, integrationIds, authorizerIds);
        } catch (RuntimeException e) {
            BodyResources partial = new BodyResources(routeIds, integrationIds, authorizerIds);
            List<RuntimeException> cleanupFailures = cleanupBodyResources(region, apiId, partial);
            if (!cleanupFailures.isEmpty()) {
                cleanupFailures.forEach(e::addSuppressed);
                throw new BodyMaterializationException(e, partial);
            }
            throw e;
        }
    }

    private Map<String, OpenApiAuthorizerBinding> materializeBodyAuthorizers(String region, String apiId,
                                                                            JsonNode body, List<String> authorizerIds) {
        Map<String, OpenApiAuthorizerBinding> bindings = new LinkedHashMap<>();
        JsonNode schemes = body.path("components").path("securitySchemes");
        if (!schemes.isObject()) {
            return bindings;
        }

        Iterator<Map.Entry<String, JsonNode>> entries = schemes.properties().iterator();
        while (entries.hasNext()) {
            Map.Entry<String, JsonNode> entry = entries.next();
            String schemeName = entry.getKey();
            JsonNode scheme = entry.getValue();
            if (!scheme.isObject()) {
                continue;
            }
            JsonNode definition = scheme.path("x-amazon-apigateway-authorizer");
            if (!definition.isObject()) {
                continue;
            }

            String type = textOrNull(definition, "type");
            String authorizerType;
            String routeAuthorizationType;
            if ("jwt".equalsIgnoreCase(type)) {
                authorizerType = "JWT";
                routeAuthorizationType = "JWT";
            } else if ("request".equalsIgnoreCase(type)) {
                authorizerType = "REQUEST";
                routeAuthorizationType = "CUSTOM";
            } else {
                throw invalidOpenApiSecurity("Authorizer " + schemeName + " must declare type jwt or request");
            }

            Map<String, Object> request = new HashMap<>();
            request.put("name", schemeName);
            request.put("authorizerType", authorizerType);
            putOpenApiAuthorizerIdentitySource(request, definition);
            putOpenApiAuthorizerValue(request, "authorizerUri", definition, "authorizerUri");
            putOpenApiAuthorizerValue(request, "authorizerCredentialsArn", definition, "authorizerCredentials");
            putOpenApiAuthorizerValue(request, "authorizerPayloadFormatVersion", definition,
                    "authorizerPayloadFormatVersion");
            putOpenApiAuthorizerValue(request, "authorizerResultTtlInSeconds", definition,
                    "authorizerResultTtlInSeconds");
            putOpenApiAuthorizerValue(request, "enableSimpleResponses", definition, "enableSimpleResponses");

            if ("JWT".equals(authorizerType)) {
                JsonNode jwt = definition.path("jwtConfiguration");
                if (!jwt.isObject()) {
                    throw invalidOpenApiSecurity("JWT authorizer " + schemeName
                            + " must declare jwtConfiguration");
                }
                Map<String, Object> jwtConfiguration = new HashMap<>();
                jwtConfiguration.put("issuer", textOrNull(jwt, "issuer"));
                jwtConfiguration.put("audience", openApiStringList(jwt.get("audience"),
                        "jwtConfiguration.audience for authorizer " + schemeName));
                request.put("jwtConfiguration", jwtConfiguration);
            }

            Authorizer created = apiGatewayV2Service.createAuthorizer(region, apiId, request);
            authorizerIds.add(created.getAuthorizerId());
            bindings.put(schemeName, new OpenApiAuthorizerBinding(routeAuthorizationType, created.getAuthorizerId()));
        }
        return bindings;
    }

    private void applyOpenApiRouteSecurity(JsonNode body, JsonNode operation, String path, String method,
                                           Map<String, OpenApiAuthorizerBinding> authorizers,
                                           Map<String, Object> routeRequest) {
        JsonNode security = operation.has("security") ? operation.get("security") : body.get("security");
        if (security == null || security.isNull() || security.isMissingNode()) {
            return;
        }
        if (!security.isArray()) {
            throw invalidOpenApiSecurity("security must be an array");
        }
        if (security.isEmpty()) {
            routeRequest.put("authorizationType", "NONE");
            return; // An operation-level empty array explicitly overrides inherited security.
        }

        // Each object is one alternative in the outer OR-list, but names inside one object are an
        // AND requirement. A V2 route can attach only one authorizer, so accepting a multi-name
        // object would silently weaken its authentication contract; AWS classifies multiple
        // security requirements as an HTTP API import error. Validate every alternative before
        // selecting a representable one.
        for (JsonNode requirement : security) {
            if (!requirement.isObject()) {
                throw invalidOpenApiSecurity("security requirements must be objects");
            }
            if (requirement.isEmpty()) {
                routeRequest.put("authorizationType", "NONE");
                return; // An empty requirement allows anonymous access by OpenAPI definition.
            }
            if (requirement.size() > 1) {
                throw invalidOpenApiSecurity(
                        "HTTP API routes do not support AND security requirements with multiple schemes");
            }
        }
        if (security.size() > 1) {
            throw invalidOpenApiSecurity(
                    "HTTP API routes do not support OR security requirements with multiple alternatives");
        }

        String unsupportedScheme = null;
        for (JsonNode requirement : security) {
            Iterator<Map.Entry<String, JsonNode>> schemes = requirement.properties().iterator();
            while (schemes.hasNext()) {
                Map.Entry<String, JsonNode> scheme = schemes.next();
                OpenApiAuthorizerBinding binding = authorizers.get(scheme.getKey());
                if (binding == null) {
                    unsupportedScheme = scheme.getKey();
                    continue;
                }
                routeRequest.put("authorizationType", binding.authorizationType());
                if (binding.authorizerId() != null) {
                    routeRequest.put("authorizerId", binding.authorizerId());
                }
                if ("JWT".equals(binding.authorizationType())) {
                    List<String> scopes = openApiStringList(scheme.getValue(),
                            "security scopes for scheme " + scheme.getKey());
                    if (!scopes.isEmpty()) {
                        routeRequest.put("authorizationScopes", scopes);
                    }
                }
                return;
            }
        }
        throw invalidOpenApiSecurity("Protected operation " + openApiRouteKey(method, path)
                + " references unsupported security scheme '" + unsupportedScheme + "'");
    }

    private static void putOpenApiAuthorizerIdentitySource(Map<String, Object> request, JsonNode definition) {
        JsonNode identitySource = definition.get("identitySource");
        if (identitySource == null || identitySource.isNull()) {
            return;
        }
        if (identitySource.isString()) {
            request.put("identitySource", JsonNodes.asText(identitySource));
            return;
        }
        request.put("identitySource", openApiStringList(identitySource, "authorizer identitySource"));
    }

    private static void putOpenApiAuthorizerValue(Map<String, Object> request, String requestKey,
                                                  JsonNode definition, String definitionKey) {
        JsonNode value = definition.get(definitionKey);
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isString()) {
            request.put(requestKey, JsonNodes.asText(value));
        } else if (value.isBoolean()) {
            request.put(requestKey, value.booleanValue());
        } else if (value.isIntegralNumber()) {
            request.put(requestKey, JsonNodes.intValue(value));
        } else {
            throw invalidOpenApiSecurity(definitionKey + " has an invalid value");
        }
    }

    private static List<String> openApiStringList(JsonNode value, String fieldName) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw invalidOpenApiSecurity(fieldName + " must be an array of strings");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : value) {
            if (!element.isString()) {
                throw invalidOpenApiSecurity(fieldName + " must be an array of strings");
            }
            values.add(JsonNodes.asText(element));
        }
        return values;
    }

    private static AwsException invalidOpenApiSecurity(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private void deleteBodyResources(StackResource r, String region, String apiId) {
        deleteBodyResources(region, apiId, new BodyResources(
                bodyResourceIds(r, BODY_ROUTE_IDS_ATTR),
                bodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR),
                bodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR)));
        r.getAttributes().remove(BODY_ROUTE_IDS_ATTR);
        r.getAttributes().remove(BODY_INTEGRATION_IDS_ATTR);
        r.getAttributes().remove(BODY_AUTHORIZER_IDS_ATTR);
    }

    private void deleteBodyResources(String region, String apiId, BodyResources resources) {
        for (String routeId : resources.routeIds()) {
            deleteRouteIfPresent(region, apiId, routeId);
        }
        for (String integrationId : resources.integrationIds()) {
            deleteIntegrationIfPresent(region, apiId, integrationId);
        }
        for (String authorizerId : resources.authorizerIds()) {
            deleteAuthorizerIfPresent(region, apiId, authorizerId);
        }
    }

    private BodyResourceState snapshotBodyResources(StackResource r, String region, String apiId) {
        List<Route> routes = new ArrayList<>();
        for (String routeId : bodyResourceIds(r, BODY_ROUTE_IDS_ATTR)) {
            try {
                routes.add(apiGatewayV2Service.getRoute(region, apiId, routeId));
            } catch (AwsException e) {
                if (e.getHttpStatus() != 404) {
                    throw e;
                }
            }
        }
        List<Integration> integrations = new ArrayList<>();
        for (String integrationId : bodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR)) {
            try {
                integrations.add(apiGatewayV2Service.getIntegration(region, apiId, integrationId));
            } catch (AwsException e) {
                if (e.getHttpStatus() != 404) {
                    throw e;
                }
            }
        }
        List<Authorizer> authorizers = new ArrayList<>();
        for (String authorizerId : bodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR)) {
            try {
                authorizers.add(apiGatewayV2Service.getAuthorizer(region, apiId, authorizerId));
            } catch (AwsException e) {
                if (e.getHttpStatus() != 404) {
                    throw e;
                }
            }
        }
        return new BodyResourceState(routes, integrations, authorizers);
    }

    private void rollbackBodyReplacement(StackResource r, String region, String apiId,
                                         BodyResources replacement, BodyResourceState previous,
                                         RuntimeException failure) {
        List<RuntimeException> cleanupFailures = cleanupBodyResources(region, apiId, replacement);

        if (previous != null) {
            storeBodyResourceIds(r, BODY_ROUTE_IDS_ATTR,
                    previous.routes().stream().map(Route::getRouteId).toList());
            storeBodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR,
                    previous.integrations().stream().map(Integration::getIntegrationId).toList());
            storeBodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR,
                    previous.authorizers().stream().map(Authorizer::getAuthorizerId).toList());
        }
        if (!cleanupFailures.isEmpty()) {
            cleanupFailures.forEach(failure::addSuppressed);
            retainBodyResourceIds(r, replacement);
        }
        if (previous == null) {
            return;
        }
        try {
            // Routes refer to integrations and authorizers, so restore both before their routes.
            for (Authorizer authorizer : previous.authorizers()) {
                apiGatewayV2Service.restoreAuthorizer(region, apiId, authorizer);
            }
            for (Integration integration : previous.integrations()) {
                apiGatewayV2Service.restoreIntegration(region, apiId, integration);
            }
            for (Route route : previous.routes()) {
                apiGatewayV2Service.restoreRoute(region, apiId, route, replacement.routeIds());
            }
        } catch (RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
            String reason = restoreFailure.getMessage() != null
                    ? restoreFailure.getMessage()
                    : restoreFailure.getClass().getSimpleName();
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    private List<RuntimeException> cleanupBodyResources(String region, String apiId, BodyResources resources) {
        List<RuntimeException> failures = new ArrayList<>();
        for (String routeId : resources.routeIds()) {
            try {
                deleteRouteIfPresent(region, apiId, routeId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        for (String integrationId : resources.integrationIds()) {
            try {
                deleteIntegrationIfPresent(region, apiId, integrationId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        for (String authorizerId : resources.authorizerIds()) {
            try {
                deleteAuthorizerIfPresent(region, apiId, authorizerId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        return failures;
    }

    private void retainBodyResourceIds(StackResource r, BodyResources resources) {
        retainBodyResourceIds(r, BODY_ROUTE_IDS_ATTR, resources.routeIds());
        retainBodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR, resources.integrationIds());
        retainBodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR, resources.authorizerIds());
    }

    private static void retainBodyResourceIds(StackResource r, String attributeName, List<String> resourceIds) {
        LinkedHashSet<String> retained = new LinkedHashSet<>(bodyResourceIds(r, attributeName));
        retained.addAll(resourceIds);
        storeBodyResourceIds(r, attributeName, new ArrayList<>(retained));
    }

    private static List<String> bodyResourceIds(StackResource r, String attributeName) {
        String ids = r.getAttributes().get(attributeName);
        return ids == null || ids.isBlank() ? List.of() : Arrays.asList(ids.split(","));
    }

    private static void storeBodyResourceIds(StackResource r, String attributeName, List<String> resourceIds) {
        if (resourceIds.isEmpty()) {
            r.getAttributes().remove(attributeName);
        } else {
            r.getAttributes().put(attributeName, String.join(",", resourceIds));
        }
    }

    private void deleteRouteIfPresent(String region, String apiId, String routeId) {
        try {
            apiGatewayV2Service.deleteRoute(region, apiId, routeId);
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
        }
    }

    private void deleteIntegrationIfPresent(String region, String apiId, String integrationId) {
        try {
            apiGatewayV2Service.deleteIntegration(region, apiId, integrationId);
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
        }
    }

    private void deleteAuthorizerIfPresent(String region, String apiId, String authorizerId) {
        try {
            apiGatewayV2Service.deleteAuthorizer(region, apiId, authorizerId);
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
        }
    }

    private record BodyResources(List<String> routeIds, List<String> integrationIds,
                                 List<String> authorizerIds) {}

    private record BodyResourceState(List<Route> routes, List<Integration> integrations,
                                     List<Authorizer> authorizers) {}

    private record OpenApiAuthorizerBinding(String authorizationType, String authorizerId) {}

    private static final class BodyMaterializationException extends RuntimeException {
        private final transient BodyResources resources;

        private BodyMaterializationException(RuntimeException cause, BodyResources resources) {
            super(cause.getMessage(), cause);
            this.resources = resources;
        }

        private BodyResources resources() {
            return resources;
        }
    }

    private static boolean isHttpApiOperation(String method) {
        return switch (method.toLowerCase(Locale.ROOT)) {
            case "get", "put", "post", "delete", "options", "head", "patch", "trace",
                    "x-amazon-apigateway-any-method" -> true;
            default -> false;
        };
    }

    private static String openApiRouteKey(String method, String path) {
        String routeMethod = "x-amazon-apigateway-any-method".equals(method) ? "ANY"
                : method.toUpperCase(Locale.ROOT);
        return routeMethod + " " + path;
    }

    private static void putOpenApiIntegrationValue(Map<String, Object> request, String requestKey,
                                                   JsonNode integration, String openApiKey) {
        String value = textOrNull(integration, openApiKey);
        if (value != null) {
            request.put(requestKey, value);
        }
    }

    private Map<String, String> parseTags(JsonNode tagsNode, CloudFormationTemplateEngine engine) {
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull()) {
            return out;
        }
        JsonNode resolved = engine.resolveNode(tagsNode);
        if (!resolved.isObject()) {
            return out;
        }
        resolved.properties().forEach(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue(), "")));
        return out;
    }

    private Map<String, Object> parseCors(JsonNode corsNode, CloudFormationTemplateEngine engine) {
        if (corsNode == null || corsNode.isNull()) {
            return null;
        }
        JsonNode cors = engine.resolvePropertyShape(corsNode);
        if (!cors.isObject() || CloudFormationTemplateEngine.callsIntrinsic(cors)) {
            return null;
        }
        Map<String, Object> out = new HashMap<>();
        cors.properties().forEach(e -> {
            if (e.getValue().isNull()) {
                return;
            }
            String key = e.getKey();
            String camel = key.isEmpty() || !Character.isUpperCase(key.charAt(0))
                    ? key
                    : Character.toLowerCase(key.charAt(0)) + key.substring(1);
            switch (camel) {
                case "maxAge" -> out.put(camel, ProvisionContext.resolveOptionalInt(cors, key, engine));
                case "allowCredentials" -> out.put(camel, Boolean.parseBoolean(engine.resolve(e.getValue())));
                default -> out.put(camel, CfnPropertyTypes.readStringList(key, e.getValue(), engine));
            }
        });
        return out;
    }

    // ── Authorizer ─────────────────────────────────────────────────────────────

    private List<String> resolveIdentitySource(JsonNode props, String source, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(source) || props.get(source).isNull()) {
            return List.of();
        }
        JsonNode resolved = engine.resolveNode(props.get(source));
        if (resolved == null) {
            return List.of();
        }
        if (resolved.isString()) {
            return List.of(JsonNodes.asText(resolved));
        }
        if (!resolved.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        resolved.forEach(v -> values.add(JsonNodes.asText(v)));
        return values;
    }

    private void provisionAuthorizer(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        Map<String, Object> req = new HashMap<>();
        req.put("name", ctx.resolveOptional(props, "Name"));
        req.put("authorizerType", ctx.resolveOptional(props, "AuthorizerType"));
        req.put("identitySource", resolveIdentitySource(props, "IdentitySource", engine));
        req.put("authorizerUri", ctx.resolveOptional(props, "AuthorizerUri"));
        req.put("authorizerCredentialsArn", ctx.resolveOptional(props, "AuthorizerCredentialsArn"));
        req.put("authorizerPayloadFormatVersion", ctx.resolveOptional(props, "AuthorizerPayloadFormatVersion"));

        String ttl = ctx.resolveOptional(props, "AuthorizerResultTtlInSeconds");
        if (ttl != null) {
            try {
                req.put("authorizerResultTtlInSeconds", Integer.parseInt(ttl));
            } catch (NumberFormatException ignored) {
                throw new AwsException("ValidationError",
                        "AuthorizerResultTtlInSeconds must be an integer", 400);
            }
        }
        String simpleResponses = ctx.resolveOptional(props, "EnableSimpleResponses");
        if (simpleResponses != null) {
            req.put("enableSimpleResponses", simpleResponses);
        }

        JsonNode jwtConfigNode = props != null ? props.get("JwtConfiguration") : null;
        if (jwtConfigNode != null && !jwtConfigNode.isNull()) {
            Map<String, Object> jwtConfig = new HashMap<>();
            jwtConfig.put("audience", resolveStringListOrEmpty(jwtConfigNode, "Audience", engine));
            jwtConfig.put("issuer", ctx.resolveOptional(jwtConfigNode, "Issuer"));
            req.put("jwtConfiguration", jwtConfig);
        }

        r.getAttributes().remove(AUTHORIZER_SNAPSHOT);
        String authorizerId;
        if (ctx.isUpdate()) {
            authorizerId = ctx.priorPhysicalId();
            Set<String> dropped = ctx.changes(AUTHORIZER, props).dropped();
            if (req.get("authorizerCredentialsArn") != null || dropped.contains("AuthorizerCredentialsArn")) {
                rememberAuthorizer(r, region, apiId, authorizerId);
                CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackAuthorizerUpdate(r),
                        () -> updateAuthorizer(region, apiId, authorizerId, req, dropped));
            } else {
                updateAuthorizer(region, apiId, authorizerId, req, dropped);
            }
        } else {
            authorizerId = apiGatewayV2Service.createAuthorizer(region, apiId, req).getAuthorizerId();
        }
        r.setPhysicalId(authorizerId);
        r.getAttributes().put("AuthorizerId", authorizerId);
        r.getAttributes().put("ApiId", apiId);
    }

    private void rememberAuthorizer(StackResource resource, String region, String apiId, String authorizerId) {
        Authorizer prior = apiGatewayV2Service.getAuthorizer(region, apiId, authorizerId);
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.set("authorizer", objectMapper.valueToTree(prior));
        resource.getAttributes().put(AUTHORIZER_SNAPSHOT, snapshot.toString());
    }

    private void updateAuthorizer(String region, String apiId, String authorizerId, Map<String, Object> req,
                                  Set<String> dropped) {
        Authorizer authorizer = apiGatewayV2Service.updateAuthorizer(region, apiId, authorizerId, req);
        if (dropped.contains("AuthorizerUri") || dropped.contains("AuthorizerPayloadFormatVersion")
                || dropped.contains("JwtConfiguration") || dropped.contains("AuthorizerResultTtlInSeconds")
                || dropped.contains("EnableSimpleResponses") || dropped.contains("AuthorizerCredentialsArn")) {
            // UpdateAuthorizer keeps a field it is not given, so a dropped one is cleared here and
            // the others keep what the update left, a value set outside the stack included.
            apiGatewayV2Service.replaceAuthorizerSettings(region, apiId, authorizerId,
                    dropped.contains("AuthorizerUri") ? null : authorizer.getAuthorizerUri(),
                    dropped.contains("AuthorizerPayloadFormatVersion")
                            ? null : authorizer.getAuthorizerPayloadFormatVersion(),
                    dropped.contains("JwtConfiguration") ? null : authorizer.getJwtConfiguration(),
                    dropped.contains("AuthorizerResultTtlInSeconds")
                            ? null : authorizer.getAuthorizerResultTtlInSeconds(),
                    dropped.contains("EnableSimpleResponses")
                            ? null : authorizer.getEnableSimpleResponses(),
                    dropped.contains("AuthorizerCredentialsArn") ? null : authorizer.getAuthorizerCredentialsArn());
        }
    }

    private boolean rollbackAuthorizerUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, AUTHORIZER_SNAPSHOT);
        if (snapshot == null) {
            return false;
        }
        Authorizer prior = objectMapper.convertValue(snapshot.required("authorizer"), Authorizer.class);
        apiGatewayV2Service.restoreAuthorizer(JsonNodes.asText(snapshot.required("region")),
                JsonNodes.asText(snapshot.required("apiId")), prior);
        resource.getAttributes().remove(AUTHORIZER_SNAPSHOT);
        return true;
    }

    // ── Route ────────────────────────────────────────────────────────────────

    private void provisionRoute(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        Map<String, Object> req = new HashMap<>();
        req.put("routeKey", ctx.resolveOptional(props, "RouteKey"));
        req.put("authorizationType", ctx.resolveOrDefault(props, "AuthorizationType", "NONE"));
        req.put("authorizerId", ctx.resolveOptional(props, "AuthorizerId"));
        // Always present (empty when the property is absent) so an UpdateStack that removes
        // AuthorizationScopes from the template clears the route's scopes instead of keeping them.
        req.put("authorizationScopes", resolveStringListOrEmpty(props, "AuthorizationScopes", ctx.engine()));
        req.put("target", ctx.resolveOptional(props, "Target"));
        Map<String, Object> requestParameters = routeParameters(props, ctx.engine());
        req.put("requestParameters", requestParameters);

        Route route;
        if (r.getPhysicalId() == null) {
            route = apiGatewayV2Service.createRoute(region, apiId, req);
        } else {
            route = apiGatewayV2Service.updateRoute(region, apiId, r.getPhysicalId(), req);
            // UpdateRoute only adds to and changes the parameters, so each one the template dropped is deleted.
            for (String key : routeParameters(ctx.priorProperties(), ctx.priorEngine()).keySet()) {
                if (!requestParameters.containsKey(key) && route.getRequestParameters() != null
                        && route.getRequestParameters().containsKey(key)) {
                    apiGatewayV2Service.deleteRouteRequestParameter(region, apiId, r.getPhysicalId(), key);
                    route = apiGatewayV2Service.getRoute(region, apiId, r.getPhysicalId());
                }
            }
            Set<String> dropped = ctx.changes(ROUTE, props).dropped();
            if (dropped.contains("AuthorizerId") || dropped.contains("Target")) {
                // UpdateRoute keeps a field it is not given, so a dropped one is cleared here and the
                // other keeps what the update left, a value set outside the stack included.
                // A route that stays JWT or CUSTOM keeps its authorizer: without it the route would be
                // served without any authorizer.
                String type = route.getAuthorizationType();
                boolean protectedRoute = "JWT".equalsIgnoreCase(type) || "CUSTOM".equalsIgnoreCase(type);
                route = apiGatewayV2Service.replaceRouteLinks(region, apiId, r.getPhysicalId(),
                        dropped.contains("AuthorizerId") && !protectedRoute ? null : route.getAuthorizerId(),
                        dropped.contains("Target") ? null : route.getTarget());
            }
        }
        r.setPhysicalId(route.getRouteId());
        r.getAttributes().put("RouteId", route.getRouteId());
    }

    // ── Integration ──────────────────────────────────────────────────────────

    private void provisionIntegration(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        Map<String, Object> req = new HashMap<>();
        String integrationSubtype = ctx.resolveOptional(props, "IntegrationSubtype");
        req.put("integrationType", ctx.resolveOptional(props, "IntegrationType"));
        req.put("integrationSubtype", integrationSubtype);
        req.put("integrationUri", ctx.resolveOptional(props, "IntegrationUri"));
        req.put("credentialsArn", ctx.resolveOptional(props, "CredentialsArn"));
        req.put("payloadFormatVersion", ctx.resolveOrDefault(props, "PayloadFormatVersion",
                ApiGatewayV2Service.defaultPayloadFormatVersion(integrationSubtype)));
        String connectionType = ctx.resolveOptional(props, "ConnectionType");
        String connectionId = ctx.resolveOptional(props, "ConnectionId");
        req.put("connectionType", connectionType);
        req.put("connectionId", connectionId);
        req.put("description", ctx.resolveOptional(props, "Description"));
        req.put("passthroughBehavior", ctx.resolveOptional(props, "PassthroughBehavior"));
        req.put("contentHandlingStrategy", ctx.resolveOptional(props, "ContentHandlingStrategy"));
        req.put("integrationMethod", ctx.resolveOrDefault(props, "IntegrationMethod", null));
        req.put("templateSelectionExpression",
                ctx.resolveOrDefault(props, "TemplateSelectionExpression", null));
        String timeout = ctx.resolveOrDefault(props, "TimeoutInMillis", null);
        int timeoutInMillis = 0;
        if (timeout != null) {
            try {
                timeoutInMillis = Integer.parseInt(timeout);
                req.put("timeoutInMillis", timeoutInMillis);
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", "TimeoutInMillis must be an integer", 400);
            }
        }
        Map<String, String> requestParameters = resolveStringMap(props, "RequestParameters", ctx.engine());
        if (requestParameters != null) {
            req.put("requestParameters", requestParameters);
        }
        Map<String, Map<String, String>> responseParameters = resolveResponseParameters(props, ctx.engine());
        if (responseParameters != null) {
            req.put("responseParameters", responseParameters);
        }
        Map<String, String> requestTemplates = resolveStringMap(props, "RequestTemplates", ctx.engine());
        if (requestTemplates != null) {
            req.put("requestTemplates", requestTemplates);
        }
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);

        Integration integration;
        if (r.getPhysicalId() == null) {
            integration = apiGatewayV2Service.createIntegration(region, apiId, req);
        } else {
            Integration prior = apiGatewayV2Service.getIntegration(region, apiId, r.getPhysicalId());
            r.getAttributes().put(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR,
                    integrationConnectionSnapshot(region, apiId, prior, req,
                            ctx.changes(INTEGRATION, props).dropped()));
            // Restore the tracked fields if a later part of this update fails.
            try {
                // A connection removed from the template is removed here too. INTERNET is the AWS default.
                apiGatewayV2Service.replaceIntegrationConnection(region, apiId, r.getPhysicalId(),
                        connectionType != null ? connectionType : "INTERNET", connectionId);
                // These fields are exactly what the template says: one it dropped is removed, and a
                // dropped TimeoutInMillis is 0, the value CreateIntegration stores when it is absent.
                apiGatewayV2Service.replaceIntegrationSettings(region, apiId, r.getPhysicalId(),
                        (String) req.get("integrationMethod"),
                        (String) req.get("templateSelectionExpression"), timeoutInMillis,
                        requestParameters, responseParameters, requestTemplates);
                if (integrationSubtype == null && prior.getIntegrationSubtype() != null) {
                    apiGatewayV2Service.replaceIntegrationSubtype(region, apiId, r.getPhysicalId(), null);
                }
                integration = apiGatewayV2Service.updateIntegration(region, apiId, r.getPhysicalId(), req);
                Set<String> dropped = ctx.changes(INTEGRATION, props).dropped();
                if (dropped.contains("CredentialsArn")) {
                    apiGatewayV2Service.replaceIntegrationCredentials(region, apiId, r.getPhysicalId(), null);
                }
                boolean websocketMember = dropped.contains("PassthroughBehavior")
                        || dropped.contains("ContentHandlingStrategy");
                boolean websocket = websocketMember && isWebSocket(region, apiId);
                if (dropped.contains("Description") || websocket) {
                    apiGatewayV2Service.clearIntegrationMembers(region, apiId, r.getPhysicalId(),
                            dropped.contains("Description"),
                            websocket && dropped.contains("PassthroughBehavior"),
                            websocket && dropped.contains("ContentHandlingStrategy"));
                }
            } catch (RuntimeException failure) {
                // The stack skips rollbackUpdate for a resource whose own update failed, so undo it here.
                try {
                    rollbackIntegrationConnection(r);
                } catch (RuntimeException restoreFailure) {
                    r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                            "Could not roll back integration " + r.getPhysicalId() + ": "
                                    + restoreFailure.getMessage());
                    if (restoreFailure != failure) {
                        failure.addSuppressed(restoreFailure);
                    }
                }
                throw failure;
            }
        }
        r.setPhysicalId(integration.getIntegrationId());
        r.getAttributes().put("IntegrationId", integration.getIntegrationId());
    }

    /**
     * The connection, settings, subtype and credentials the integration had before this update, and
     * whether the update also changes another field. UpdateIntegration keeps a field the request
     * leaves out, so only a value that is set and differs counts as a change.
     */
    private String integrationConnectionSnapshot(String region, String apiId, Integration prior,
                                                 Map<String, Object> req, Set<String> dropped) {
        boolean otherFieldChanged = changes(req.get("integrationType"), prior.getIntegrationType())
                || removes(dropped, "Description", prior.getDescription())
                || removes(dropped, "PassthroughBehavior", prior.getPassthroughBehavior())
                || removes(dropped, "ContentHandlingStrategy", prior.getContentHandlingStrategy())
                || changes(req.get("integrationUri"), prior.getIntegrationUri())
                || changes(req.get("payloadFormatVersion"), prior.getPayloadFormatVersion())
                || changes(req.get("description"), prior.getDescription())
                || ((req.get("passthroughBehavior") != null || req.get("contentHandlingStrategy") != null)
                    && isWebSocket(region, apiId)
                    && (changes(req.get("passthroughBehavior"), prior.getPassthroughBehavior())
                        || changes(req.get("contentHandlingStrategy"), prior.getContentHandlingStrategy())));
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.put("connectionType", prior.getConnectionType());
        snapshot.put("connectionId", prior.getConnectionId());
        snapshot.put("integrationMethod", prior.getIntegrationMethod());
        snapshot.put("templateSelectionExpression", prior.getTemplateSelectionExpression());
        snapshot.put("timeoutInMillis", prior.getTimeoutInMillis());
        snapshot.set("requestParameters", objectMapper.valueToTree(prior.getRequestParameters()));
        snapshot.set("responseParameters", objectMapper.valueToTree(prior.getResponseParameters()));
        snapshot.set("requestTemplates", objectMapper.valueToTree(prior.getRequestTemplates()));
        snapshot.put("integrationSubtype", prior.getIntegrationSubtype());
        snapshot.put("credentialsArn", prior.getCredentialsArn());
        snapshot.put("otherFieldChanged", otherFieldChanged);
        return snapshot.toString();
    }

    // UpdateIntegration applies PassthroughBehavior and ContentHandlingStrategy on WebSocket APIs only.
    private boolean isWebSocket(String region, String apiId) {
        return "WEBSOCKET".equals(apiGatewayV2Service.getApi(region, apiId).getProtocolType());
    }

    private static boolean removes(Set<String> dropped, String property, String current) {
        return current != null && dropped.contains(property);
    }

    private static boolean changes(Object requested, String current) {
        return requested != null && !requested.equals(current);
    }

    /**
     * Puts the connection, settings and credentials back from the snapshot taken before the update. Answers
     * true only when the update changed nothing else: this provisioner keeps no copy of the other
     * fields, so the stack must still report that their rollback is not implemented.
     */
    private boolean rollbackIntegrationConnection(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);
        if (raw == null) {
            return false;
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            LOG.errorv("Could not parse integration connection snapshot for {0}: {1}",
                    resource.getLogicalId(), e.getMessage());
            return false;
        }
        apiGatewayV2Service.replaceIntegrationConnection(JsonNodes.asText(snapshot.path("region")),
                JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                textOrNull(snapshot, "connectionType"), textOrNull(snapshot, "connectionId"));
        apiGatewayV2Service.replaceIntegrationSettings(JsonNodes.asText(snapshot.path("region")),
                JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                textOrNull(snapshot, "integrationMethod"), textOrNull(snapshot, "templateSelectionExpression"),
                JsonNodes.asInt(snapshot.path("timeoutInMillis"), 0), stringMapOrNull(snapshot.path("requestParameters")),
                responseParametersOrNull(snapshot.path("responseParameters")),
                stringMapOrNull(snapshot.path("requestTemplates")));
        if (snapshot.has("integrationSubtype")) {
            apiGatewayV2Service.replaceIntegrationSubtype(JsonNodes.asText(snapshot.path("region")),
                    JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                    textOrNull(snapshot, "integrationSubtype"));
        }
        if (snapshot.has("credentialsArn")) {
            apiGatewayV2Service.replaceIntegrationCredentials(JsonNodes.asText(snapshot.path("region")),
                    JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                    textOrNull(snapshot, "credentialsArn"));
        }
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);
        return !JsonNodes.asBoolean(snapshot.path("otherFieldChanged"), false);
    }

    private static Map<String, String> stringMapOrNull(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        return out;
    }

    private Map<String, Map<String, String>> responseParametersOrNull(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return objectMapper.convertValue(node, new TypeReference<Map<String, Map<String, String>>>() {});
    }

    // ── Stage ────────────────────────────────────────────────────────────────

    /** A route's {@code RequestParameters} as CreateRoute takes them, empty when the template declares none. */
    private static Map<String, Object> routeParameters(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        if (props == null || !props.hasNonNull("RequestParameters")) {
            return parameters;
        }
        JsonNode declared = engine.resolveNodeOmittingNoValue(props.get("RequestParameters"));
        if (declared == null) {
            return parameters;
        }
        for (Map.Entry<String, JsonNode> parameter : declared.properties()) {
            Map<String, Object> constraints = new HashMap<>();
            JsonNode required = parameter.getValue().path("Required");
            if (!required.isMissingNode() && !required.isNull()) {
                String text = JsonNodes.asText(required);
                // CloudFormation takes a boolean written as a string, and API Gateway refuses anything else.
                constraints.put("required", "true".equals(text) || "false".equals(text) ? Boolean.valueOf(text) : text);
            }
            parameters.put(parameter.getKey(), constraints);
        }
        return parameters;
    }

    /**
     * StageName is create-only, so a new name creates a stage. The {@code engine} row in
     * {@code replacement-policy.tsv} has the old one deleted once the stack update commits. The name is compared with
     * the deployed stage's, not the previous template's, so a stage deployed under another name than its template
     * declares is replaced too. A new ApiId under the same name is not carried out: it fails, and a stage of that name
     * on the new API is not taken for the deployed one.
     */
    private void provisionStage(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        String stageName = ctx.resolveOptional(props, "StageName");

        Map<String, Object> req = new HashMap<>();
        req.put("stageName", stageName);
        req.put("autoDeploy", ctx.resolveOrDefault(props, "AutoDeploy", "false"));
        Map<String, String> stageVariables = parseStageVariables(props, engine);
        if (stageVariables == null && ctx.changes(STAGE, props).dropped().contains("StageVariables")) {
            // The service replaces the variables on a non-null map, so an empty one clears them.
            stageVariables = new LinkedHashMap<>();
        }
        if (stageVariables != null) {
            req.put("stageVariables", stageVariables);
        }

        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        boolean replaces = ctx.isUpdate() && stageName != null && !stageName.equals(ctx.priorPhysicalId());
        if (ctx.isUpdate() && !replaces) {
            String deployedApi = deployedStageApi(r, ctx);
            if (deployedApi != null && !deployedApi.equals(apiId)
                    && CfnLookups.findOrNull("API Gateway V2 stage", r.getPhysicalId(),
                            () -> apiGatewayV2Service.getStage(region, apiId, r.getPhysicalId()),
                            "NotFoundException") != null) {
                throw new AwsException("ConflictException", "Stage already exists", 409);
            }
            apiGatewayV2Service.updateStage(region, apiId, r.getPhysicalId(), req);
        } else {
            CfnPropertyTypes.requireText("StageName", stageName);
            apiGatewayV2Service.createStage(region, apiId, req);
            r.setPhysicalId(stageName);
        }
        recordStageApi(r, ctx, apiId, replaces);
    }

    private void recordStageApi(StackResource r, ProvisionContext ctx, String apiId, boolean replaces) {
        if (r.getPhysicalId() == null) {
            return;
        }
        ObjectNode apis = stageApis(r);
        if (replaces) {
            apis.put(ctx.priorPhysicalId(), deployedStageApi(r, ctx));
        }
        apis.put(r.getPhysicalId(), apiId);
        r.getAttributes().put(STAGE_APIS_ATTR, apis.toString());
    }

    /** The api id of the stage the update started from, or null when neither the record nor the template has it. */
    private String deployedStageApi(StackResource r, ProvisionContext ctx) {
        String recorded = textOrNull(stageApis(r), ctx.priorPhysicalId());
        if (recorded != null || !ctx.previouslyDeclared("ApiId")) {
            return recorded;
        }
        // A stage deployed before its API was recorded is on the one the previous template names.
        return ctx.priorEngine().resolve(ctx.priorProperties().get("ApiId"));
    }

    private ObjectNode stageApis(StackResource r) {
        String recorded = r.getAttributes().get(STAGE_APIS_ATTR);
        if (recorded != null) {
            try {
                if (objectMapper.readTree(recorded) instanceof ObjectNode apis) {
                    return apis;
                }
            } catch (JacksonException e) {
                LOG.warnv("Unreadable stage APIs on {0}, ignoring them: {1}", r.getLogicalId(), e.getMessage());
            }
        }
        return objectMapper.createObjectNode();
    }

    // ── Deployment ───────────────────────────────────────────────────────────

    private void provisionDeployment(StackResource r, JsonNode props, ProvisionContext ctx) {
        // Deployments are immutable point-in-time snapshots; on redeploy keep the existing one
        // rather than minting a duplicate (idempotent re-deploy).
        if (r.getPhysicalId() != null) {
            return;
        }
        String apiId = ctx.resolveOptional(props, "ApiId");
        Map<String, Object> req = new HashMap<>();
        req.put("description", ctx.resolveOptional(props, "Description"));

        Deployment deployment = apiGatewayV2Service.createDeployment(ctx.region(), apiId, req);
        r.setPhysicalId(deployment.getDeploymentId());
        r.getAttributes().put("DeploymentId", deployment.getDeploymentId());
    }

    // ── VpcLink ──────────────────────────────────────────────────────────────

    /**
     * Creates the VPC link, or updates it in place when its subnets and security groups did not
     * change: on AWS only {@code Name} and {@code Tags} update without replacement. Any other change
     * creates a new link, and {@link ReplacementCleanup} deletes the old one after the update.
     */
    private void provisionVpcLink(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationError", VPC_LINK + " requires Name", 400);
        }
        List<String> subnetIds = ctx.resolveStringList(props, "SubnetIds");
        if (subnetIds.isEmpty()) {
            throw new AwsException("ValidationError", VPC_LINK + " requires SubnetIds", 400);
        }
        List<String> securityGroupIds = ctx.resolveStringList(props, "SecurityGroupIds");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());

        VpcLink prior = ctx.isUpdate() ? findVpcLink(region, ctx.priorPhysicalId()) : null;
        String vpcLinkId;
        if (prior != null && subnetIds.equals(listOrEmpty(prior.getSubnetIds()))
                && securityGroupIds.equals(listOrEmpty(prior.getSecurityGroupIds()))) {
            vpcLinkId = prior.getVpcLinkId();
            r.getAttributes().put(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR, vpcLinkSnapshot(prior, region));
            r.setPhysicalId(vpcLinkId);
            // Tags go first: the service refuses a reserved tag key, and refusing it before the
            // rename leaves the name as the stack last committed it.
            try {
                reconcileVpcLinkTags(region, vpcLinkId, tags);
                apiGatewayV2Service.updateVpcLink(region, vpcLinkId, Map.of("name", name));
            } catch (RuntimeException failure) {
                // The stack skips rollbackUpdate for a resource whose own update failed, so undo it here.
                try {
                    rollbackVpcLinkUpdate(r);
                } catch (RuntimeException restoreFailure) {
                    r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                            "Could not roll back the update of VPC link " + vpcLinkId + ": "
                                    + restoreFailure.getMessage());
                    if (restoreFailure != failure) {
                        failure.addSuppressed(restoreFailure);
                    }
                }
                throw failure;
            }
        } else {
            Map<String, Object> req = new HashMap<>();
            req.put("name", name);
            req.put("subnetIds", subnetIds);
            req.put("securityGroupIds", securityGroupIds);
            if (!tags.isEmpty()) {
                req.put("tags", tags);
            }
            vpcLinkId = apiGatewayV2Service.createVpcLink(region, req).getVpcLinkId();
        }
        r.setPhysicalId(vpcLinkId);
        r.getAttributes().put("VpcLinkId", vpcLinkId);
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private VpcLink findVpcLink(String region, String vpcLinkId) {
        return CfnLookups.findOrNull("VPC link", vpcLinkId,
                () -> apiGatewayV2Service.getVpcLink(region, vpcLinkId), "NotFoundException");
    }

    private void reconcileVpcLinkTags(String region, String vpcLinkId, Map<String, String> desired) {
        String arn = AwsArnUtils.Arn.of("apigateway", region, "", "/vpclinks/" + vpcLinkId).toString();
        Map<String, String> current = apiGatewayV2Service.getTags(arn);
        // Only new or changed tags are sent: TagResource refuses a reserved key, even one the link
        // already carries from its creation.
        Map<String, String> changed = new LinkedHashMap<>();
        desired.forEach((key, value) -> {
            if (!value.equals(current.get(key))) {
                changed.put(key, value);
            }
        });
        if (!changed.isEmpty()) {
            apiGatewayV2Service.tagResource(arn, changed);
        }
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            apiGatewayV2Service.untagResource(arn, stale);
        }
    }

    private String vpcLinkSnapshot(VpcLink link, String region) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("name", link.getName());
        ObjectNode tags = snapshot.putObject("tags");
        if (link.getTags() != null) {
            link.getTags().forEach(tags::put);
        }
        return snapshot.toString();
    }

    /**
     * Puts the name and tags back from the snapshot taken before an in-place update. With no
     * snapshot, this update did not change the link.
     */
    private boolean rollbackVpcLinkUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            LOG.errorv("Could not parse VPC link update snapshot for {0}: {1}",
                    resource.getLogicalId(), e.getMessage());
            return false;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        Map<String, String> tags = new LinkedHashMap<>();
        snapshot.path("tags").properties().forEach(e -> tags.put(e.getKey(), JsonNodes.asText(e.getValue())));
        if (snapshot.path("name").isString()) {
            apiGatewayV2Service.updateVpcLink(region, resource.getPhysicalId(),
                    Map.of("name", JsonNodes.asText(snapshot.path("name"))));
        }
        reconcileVpcLinkTags(region, resource.getPhysicalId(), tags);
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private static List<String> listOrEmpty(List<String> values) {
        return values == null ? List.of() : values;
    }

    // ── Local copies of shared utilities (still used by staying monolith types) ──

    private static String textOrNull(JsonNode node, String field) {
        return node != null && node.hasNonNull(field) ? JsonNodes.asText(node.path(field)) : null;
    }

    private List<String> resolveStringListOrEmpty(JsonNode props, String source,
                                                  CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(source) || props.get(source).isNull()) {
            return List.of();
        }
        JsonNode resolved = engine.resolveNode(props.get(source));
        if (resolved == null || !resolved.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        resolved.forEach(v -> values.add(JsonNodes.asText(v)));
        return values;
    }

    private Map<String, String> parseStageVariables(JsonNode props, CloudFormationTemplateEngine engine) {
        return resolveStringMap(props, "StageVariables", engine);
    }

    /**
     * Resolves an object property to a string map in template order, or null when absent or not an
     * object. An entry whose value is a selected {@code AWS::NoValue} is left out.
     */
    private static Map<String, String> resolveStringMap(JsonNode props, String name,
                                                        CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = engine.resolveNodeOmittingNoValue(props.get(name));
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        resolved.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        return out;
    }

    /**
     * Resolves ResponseParameters from its template shape, a {@code ResponseParameters} list of
     * Destination and Source pairs under each status code, to the API's map of status code to
     * mappings, or null when absent or not an object.
     */
    private static Map<String, Map<String, String>> resolveResponseParameters(JsonNode props,
                                                                           CloudFormationTemplateEngine engine) {
        if (props == null || !props.has("ResponseParameters") || props.get("ResponseParameters").isNull()) {
            return null;
        }
        JsonNode resolved = engine.resolveNodeOmittingNoValue(props.get("ResponseParameters"));
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        resolved.properties().iterator().forEachRemaining(statusCode -> {
            Map<String, String> mappings = new LinkedHashMap<>();
            statusCode.getValue().path("ResponseParameters").forEach(parameter ->
                    mappings.put(JsonNodes.asText(parameter.path("Destination")), JsonNodes.asText(parameter.path("Source"))));
            out.put(statusCode.getKey(), mappings);
        });
        return out;
    }
}

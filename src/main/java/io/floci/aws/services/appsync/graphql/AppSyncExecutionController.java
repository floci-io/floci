package io.floci.aws.services.appsync.graphql;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.appsync.GraphqlSidecarClient;
import io.floci.aws.services.appsync.GraphqlSidecarClient.DenyField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlanResult;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlannedField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.ResolveField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.ResolveSpec;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuthContext;
import io.floci.aws.services.appsync.graphql.auth.AuthMiddleware;
import io.floci.aws.services.appsync.graphql.auth.AuthRequestInfo;
import io.floci.aws.services.appsync.graphql.auth.SidecarFieldAuthorizationPlanner;
import io.floci.aws.services.appsync.graphql.resolver.AppSyncResolverError;
import io.floci.aws.services.appsync.graphql.resolver.AppSyncResolverExecutor;
import io.floci.aws.services.appsync.graphql.resolver.ResolverCallbackSessions;
import io.floci.aws.services.appsync.model.AuthenticationType;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.services.appsync.model.Resolver;
import io.floci.aws.services.appsync.model.ResolverKind;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * AppSync GraphQL data-plane HTTP endpoint (separate from management {@code AppSyncController}).
 * Accepts {@code application/graphql} and {@code application/json}.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AppSyncExecutionController {

    private static final Logger LOG = Logger.getLogger(AppSyncExecutionController.class);
    private static final String HEADER_ERROR_TYPE = "x-amzn-errortype";
    /** Matches the sidecar's own default; one execution level rarely has more fields than this. */
    private static final int RESOLVE_MAX_BATCH = 100;

    private final AppSyncService appSyncService;
    private final SchemaRegistry schemaRegistry;
    private final SidecarSchemaCompiler schemaCompiler;
    private final SidecarFieldAuthorizationPlanner fieldAuthorizationPlanner;
    private final GraphqlSidecarClient sidecarClient;
    private final AppSyncErrorFormatter errorFormatter;
    private final ObjectMapper objectMapper;
    private final AuthMiddleware authMiddleware;
    private final RequestContext requestContext;
    private final RegionResolver regionResolver;
    private final AppSyncResolverExecutor resolverExecutor;
    private final ResolverCallbackSessions callbackSessions;
    private final ContainerReachableEndpoint reachableEndpoint;

    @Inject
    public AppSyncExecutionController(AppSyncService appSyncService,
                                      SchemaRegistry schemaRegistry,
                                      SidecarSchemaCompiler schemaCompiler,
                                      SidecarFieldAuthorizationPlanner fieldAuthorizationPlanner,
                                      GraphqlSidecarClient sidecarClient,
                                      AppSyncErrorFormatter errorFormatter,
                                      ObjectMapper objectMapper,
                                      AuthMiddleware authMiddleware,
                                      RequestContext requestContext,
                                      RegionResolver regionResolver,
                                      AppSyncResolverExecutor resolverExecutor,
                                      ResolverCallbackSessions callbackSessions,
                                      ContainerReachableEndpoint reachableEndpoint) {
        this.appSyncService = appSyncService;
        this.schemaRegistry = schemaRegistry;
        this.schemaCompiler = schemaCompiler;
        this.fieldAuthorizationPlanner = fieldAuthorizationPlanner;
        this.sidecarClient = sidecarClient;
        this.errorFormatter = errorFormatter;
        this.objectMapper = objectMapper;
        this.authMiddleware = authMiddleware;
        this.requestContext = requestContext;
        this.regionResolver = regionResolver;
        this.resolverExecutor = resolverExecutor;
        this.callbackSessions = callbackSessions;
        this.reachableEndpoint = reachableEndpoint;
    }

    /**
     * An API's endpoint names no Region, so a request reaches the API whatever Region it is signed for, or none with
     * an API key, and runs in the API's Region, where its data sources, resolvers and functions are. A request for an
     * API that doesn't exist is answered as before.
     */
    @POST
    @Path("/v1/apis/{apiId}/graphql")
    public Response execute(@PathParam("apiId") String apiId,
                            @Context HttpHeaders headers,
                            String body) {
        Optional<String> apiRegion;
        try {
            apiRegion = appSyncService.graphqlApiRegion(apiId);
        } catch (RuntimeException e) {
            // Stay on the data-plane errors envelope, as a failed lookup of the API itself does.
            LOG.errorv(e, "Unexpected failure looking up API {0}", apiId);
            return graphqlError(500, "InternalFailure", "InternalFailure");
        }
        return apiRegion
                .map(region -> RequestScopes.callAs(null, region, () -> executeInItsRegion(apiId, headers, body)))
                .orElseGet(() -> executeInItsRegion(apiId, headers, body));
    }

    private Response executeInItsRegion(String apiId, HttpHeaders headers, String body) {
        try {
            if (!isAcceptedContentType(headers)) {
                return graphqlError(400, "MalformedHttpRequestException",
                        AppSyncErrorFormatter.MSG_UNABLE_TO_PARSE);
            }

            ParsedRequest parsed;
            try {
                parsed = parseBody(body);
            } catch (AppSyncTransportException e) {
                return graphqlError(e.getHttpStatus(), e.getErrorType(), e.getMessage());
            }

            GraphqlApi api;
            try {
                api = appSyncService.getGraphqlApi(apiId);
            } catch (AwsException e) {
                if (e.getHttpStatus() == 404) {
                    return graphqlError(404, "NotFoundException", e.getMessage());
                }
                // Stay on the data-plane errors envelope; never leak to AwsExceptionMapper (__type).
                LOG.errorv(e, "Unexpected AwsException looking up API {0}", apiId);
                return graphqlError(500, "InternalFailure", "InternalFailure");
            }

            AppSyncAuthContext authContext;
            try {
                authContext = authMiddleware.authenticate(
                        headerMap(headers), api, authRequestInfo(parsed, headers, body));
            } catch (AppSyncTransportException e) {
                return graphqlError(e.getHttpStatus(), e.getErrorType(), e.getMessage());
            }

            Optional<String> sdlOpt = schemaRegistry.getSdl(apiId);
            try {
                if (sdlOpt.isEmpty()) {
                    fieldAuthorizationPlanner.requirePermission(null, authContext);
                    return graphqlError(502, "GraphQLSchemaException",
                            AppSyncErrorFormatter.MSG_NO_SCHEMA);
                }
                String preparedSdl = schemaCompiler.withDirectivesAndScalars(sdlOpt.get());
                Map<String, String> scalars = schemaCompiler.scalarKindMapping();
                PlanResult plan = sidecarClient.plan(preparedSdl, scalars, parsed.query(), parsed.operationName());
                fieldAuthorizationPlanner.requirePermission(plan, authContext);
                if ("SUBSCRIPTION".equals(plan.operationType())) {
                    // Real AppSync serves subscriptions over its separate realtime endpoint, not
                    // this plain-HTTP one; graphql-java itself has no opinion on that, so Floci
                    // rejects it before ever calling /v1/execute.
                    return Response.ok(errorFormatter.format(operationNotSupported())).type(MediaType.APPLICATION_JSON).build();
                }
                List<DenyField> denyFields = fieldAuthorizationPlanner.planDenyFields(plan, authContext);
                Map<String, Object> rawResult = executeQuery(apiId, preparedSdl, scalars, parsed,
                        denyFields, plan, authContext, headers.getRequestHeaders());
                return Response.ok(errorFormatter.format(rawResult)).type(MediaType.APPLICATION_JSON).build();
            } catch (AppSyncTransportException e) {
                return graphqlError(e.getHttpStatus(), e.getErrorType(), e.getMessage());
            }
        } catch (RuntimeException e) {
            LOG.errorv(e, "Unexpected error executing GraphQL for API {0}", apiId);
            return graphqlError(500, "InternalFailure", "InternalFailure");
        }
    }

    /**
     * Internal service delivery, after the adapter has resolved and checked the target role.
     * Authorization failures reject the complete plan before any mutation can have side effects.
     */
    public Map<String, Object> executeServiceMutation(String apiId, String query, Map<String, Object> variables,
                                                     AppSyncAuthContext auth, Predicate<PlannedField> permission) {
        if (auth == null || auth.authenticationType() != AuthenticationType.AWS_IAM
                || auth.graphqlApi() == null || !apiId.equals(auth.graphqlApi().getApiId())) {
            throw new AwsException("AccessDeniedException", "A service mutation requires an IAM identity.", 403);
        }
        String sdl = schemaRegistry.getSdl(apiId).orElseThrow(() -> new AppSyncTransportException(
                502, "GraphQLSchemaException", AppSyncErrorFormatter.MSG_NO_SCHEMA));
        String preparedSdl = schemaCompiler.withDirectivesAndScalars(sdl);
        Map<String, String> scalars = schemaCompiler.scalarKindMapping();
        PlanResult plan = sidecarClient.plan(preparedSdl, scalars, query, null);
        if (!"MUTATION".equals(plan.operationType())) {
            throw new AwsException("ValidationException", "An AppSync target requires a mutation operation.", 400);
        }
        List<DenyField> denied = fieldAuthorizationPlanner.planDenyFields(plan, auth, permission);
        if (!denied.isEmpty()) {
            throw new AwsException("AccessDeniedException", "The target role may not access every selected field.", 403);
        }
        return executeQuery(apiId, preparedSdl, scalars, new ParsedRequest(query, variables, null),
                denied, plan, auth, Map.of());
    }

    /**
     * Runs the query on the sidecar, wiring the resolver callback when any field the query touches
     * actually has a resolver. Without one, the sidecar resolves every field over a null root value
     * exactly as before, so an API with no resolvers costs no session and no callback.
     */
    private Map<String, Object> executeQuery(String apiId, String preparedSdl, Map<String, String> scalars,
                                             ParsedRequest parsed, List<DenyField> denyFields,
                                             PlanResult plan, AppSyncAuthContext authContext,
                                             Map<String, List<String>> requestHeaders) {
        CallbackPlan callbacks = resolverBackedFields(apiId, plan, denyFields);
        if (callbacks.fields().isEmpty()) {
            return sidecarClient.execute(preparedSdl, scalars, parsed.query(), parsed.variables(),
                    parsed.operationName(), denyFields);
        }
        try (ResolverCallbackSessions.Session session =
                     callbackSessions.open(apiId, authContext.identity(), authContext.authType(),
                             authContext.accountId(), authContext.region(), resolverHeaders(requestHeaders))) {
            ResolveSpec resolve = new ResolveSpec(reachableEndpoint.baseUrl() + "/_floci/appsync/resolve",
                    session.token(), callbacks.fields(), callbacks.maxBatch());
            Map<String, Object> result = sidecarClient.execute(preparedSdl, scalars, parsed.query(),
                    parsed.variables(), parsed.operationName(), denyFields, resolve);
            return withAppendedErrors(result, session.appendedErrors());
        }
    }

    /**
     * The coordinates the sidecar should call back for: every planned field that has a resolver and
     * is not already denied, since {@code denyFields} wins and a denied field must never reach one.
     */
    private CallbackPlan resolverBackedFields(String apiId, PlanResult plan, List<DenyField> denyFields) {
        Set<String> denied = new HashSet<>();
        for (DenyField deny : denyFields) {
            denied.add(deny.typeName() + "." + deny.fieldName());
        }
        Map<String, ResolveField> wired = new LinkedHashMap<>();
        int maxBatch = RESOLVE_MAX_BATCH;
        for (PlannedField field : plan.fields()) {
            String key = field.typeName() + "." + field.fieldName();
            if (denied.contains(key) || wired.containsKey(key)) {
                continue;
            }
            try {
                Resolver resolver = resolverExecutor.findResolver(apiId, field.typeName(), field.fieldName());
                if (resolver == null) {
                    continue;
                }
                wired.put(key, new ResolveField(field.typeName(), field.fieldName()));
                if (usesHttpDataSource(apiId, resolver)) {
                    maxBatch = 1;
                }
            } catch (AwsException e) {
                // Keep errors on the affected field, including metadata changed during execution.
                wired.put(key, new ResolveField(field.typeName(), field.fieldName()));
                maxBatch = 1;
                LOG.debugv("Could not plan callback batching for {0}.{1}", field.typeName(), field.fieldName());
            }
        }
        return new CallbackPlan(List.copyOf(wired.values()), maxBatch);
    }

    private boolean usesHttpDataSource(String apiId, Resolver resolver) {
        if (resolver.getKind() != ResolverKind.PIPELINE) {
            return isHttpDataSource(apiId, resolver.getDataSourceName());
        }
        Object functions = resolver.getPipelineConfig() == null ? null : resolver.getPipelineConfig().get("functions");
        if (functions instanceof List<?> ids) {
            for (Object id : ids) {
                String dataSource = appSyncService.getFunction(apiId, String.valueOf(id)).getDataSourceName();
                if (isHttpDataSource(apiId, dataSource)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isHttpDataSource(String apiId, String name) {
        return name != null && !name.isBlank() && appSyncService.getDataSource(apiId, name).getType() == DataSourceType.HTTP;
    }

    // HTTP invocations each need their own callback deadline. The sidecar dispatches chunks
    // concurrently for queries and still executes root mutation fields in their original order.
    private record CallbackPlan(List<ResolveField> fields, int maxBatch) { }

    /**
     * {@code util.appendError} reports errors <em>and</em> keeps the data, which the sidecar's
     * per-field callback response cannot say (it carries a value or an error, never both). They
     * come back on the session instead and join the envelope here.
     */
    private static Map<String, Object> withAppendedErrors(Map<String, Object> result,
                                                          List<AppSyncResolverError> appended) {
        if (appended.isEmpty()) {
            return result;
        }
        Map<String, Object> merged = new LinkedHashMap<>(result);
        List<Object> errors = new ArrayList<>();
        if (merged.get("errors") instanceof List<?> existing) {
            errors.addAll(existing);
        }
        for (AppSyncResolverError error : appended) {
            errors.add(envelopeError(error));
        }
        merged.put("errors", errors);
        return merged;
    }

    /** The sidecar's own error shape, so {@link AppSyncErrorFormatter} reads both kinds the same way. */
    private static Map<String, Object> envelopeError(AppSyncResolverError error) {
        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put("type", error.errorType());
        extensions.put("data", error.data());
        extensions.put("info", error.errorInfo());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("message", error.message());
        if (error.path() != null && !error.path().isEmpty()) {
            entry.put("path", error.path());
        }
        entry.put("extensions", extensions);
        return entry;
    }

    private boolean isAcceptedContentType(HttpHeaders headers) {
        String contentType = headers.getHeaderString(HttpHeaders.CONTENT_TYPE);
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        String normalized = contentType.toLowerCase(Locale.ROOT).trim();
        int semicolon = normalized.indexOf(';');
        if (semicolon >= 0) {
            normalized = normalized.substring(0, semicolon).trim();
        }
        return "application/json".equals(normalized) || "application/graphql".equals(normalized);
    }

    private ParsedRequest parseBody(String body) {
        if (body == null || body.isBlank()) {
            throw new AppSyncTransportException(400, "MalformedHttpRequestException",
                    AppSyncErrorFormatter.MSG_EMPTY_BODY);
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (JacksonException e) {
            throw new AppSyncTransportException(400, "MalformedHttpRequestException",
                    AppSyncErrorFormatter.MSG_UNABLE_TO_PARSE);
        }

        if (root == null || root.isNull() || root.isArray() || !root.isObject()) {
            throw new AppSyncTransportException(400, "MalformedHttpRequestException",
                    AppSyncErrorFormatter.MSG_UNABLE_TO_PARSE);
        }
        if (root.isEmpty()) {
            throw new AppSyncTransportException(400, "MalformedHttpRequestException",
                    AppSyncErrorFormatter.MSG_UNABLE_TO_PARSE);
        }

        JsonNode queryNode = root.get("query");
        if (queryNode == null || !queryNode.isString()) {
            throw new AppSyncTransportException(400, "MalformedHttpRequestException",
                    AppSyncErrorFormatter.MSG_UNABLE_TO_PARSE);
        }
        // Blank queries are valid GraphQL-over-HTTP JSON and become SyntaxError (HTTP 200)
        // via graphql-java — not MalformedHttpRequestException (400).
        String query = JsonNodes.asText(queryNode);

        Map<String, Object> variables = null;
        JsonNode variablesNode = root.get("variables");
        if (variablesNode != null && !variablesNode.isNull()) {
            if (!variablesNode.isObject()) {
                throw new AppSyncTransportException(400, "MalformedHttpRequestException",
                        AppSyncErrorFormatter.MSG_UNABLE_TO_PARSE);
            }
            variables = objectMapper.convertValue(variablesNode, Map.class);
        }

        String operationName = null;
        JsonNode opNode = root.get("operationName");
        if (opNode != null && !opNode.isNull()) {
            if (!opNode.isString()) {
                throw new AppSyncTransportException(400, "MalformedHttpRequestException",
                        AppSyncErrorFormatter.MSG_UNABLE_TO_PARSE);
            }
            operationName = JsonNodes.asText(opNode);
        }

        return new ParsedRequest(query, variables, operationName);
    }

    /** {@code getHeaderString} joins repeated values with commas, which can also be part of a single value. */
    private static Map<String, Object> resolverHeaders(Map<String, List<String>> headers) {
        Map<String, Object> result = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            if (!HttpHeaders.COOKIE.equalsIgnoreCase(name) && !values.isEmpty()) {
                result.put(name.toLowerCase(Locale.ROOT), values.size() == 1 ? values.getFirst() : List.copyOf(values));
            }
        });
        return result;
    }

    private Map<String, String> headerMap(HttpHeaders headers) {
        Map<String, String> map = new HashMap<>();
        if (headers == null || headers.getRequestHeaders() == null) {
            return map;
        }
        for (String name : headers.getRequestHeaders().keySet()) {
            if (name != null) {
                map.put(name, headers.getHeaderString(name));
            }
        }
        return map;
    }

    private AuthRequestInfo authRequestInfo(ParsedRequest parsed, HttpHeaders headers, String rawBody) {
        String accountId = requestContext.getAccountId() != null ? requestContext.getAccountId() : "000000000000";
        String region = requestContext.getRegion() != null
                ? requestContext.getRegion()
                : regionResolver.getDefaultRegion();
        String requestId = headers.getHeaderString("x-amzn-RequestId");
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        return new AuthRequestInfo(
                parsed.query(),
                parsed.operationName(),
                parsed.variables() == null ? Map.of() : parsed.variables(),
                sourceIp(headers),
                requestId,
                accountId,
                region,
                headerMap(headers),
                rawBody);
    }

    private static List<String> sourceIp(HttpHeaders headers) {
        List<String> ips = new ArrayList<>();
        String forwarded = headers.getHeaderString("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            for (String part : forwarded.split(",")) {
                if (!part.isBlank()) {
                    ips.add(part.trim());
                }
            }
        }
        if (ips.isEmpty()) {
            ips.add("127.0.0.1");
        }
        return ips;
    }

    private static Map<String, Object> operationNotSupported() {
        Map<String, Object> error = new HashMap<>();
        error.put("message", "Subscriptions are not supported over HTTP");
        error.put("extensions", Map.of("classification", "OperationNotSupported"));
        return Map.of("errors", List.of(error));
    }

    private Response graphqlError(int status, String errorType, String message) {
        return Response.status(status)
                .header(HEADER_ERROR_TYPE, errorType)
                .type(MediaType.APPLICATION_JSON)
                .entity(errorFormatter.transportError(errorType, message))
                .build();
    }

    private record ParsedRequest(String query, Map<String, Object> variables, String operationName) {}
}

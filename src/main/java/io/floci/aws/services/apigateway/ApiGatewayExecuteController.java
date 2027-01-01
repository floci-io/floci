package io.floci.aws.services.apigateway;

// REST and v2 both define Authorizer; the less-used REST type is qualified below.

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CookieHeaders;
import io.floci.aws.core.common.HttpHeaderFields;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.JsonPaths;
import io.floci.aws.core.common.LambdaFunctionErrors;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.WireProtocol;
import io.floci.aws.core.common.auth.SigV4AuthorizationHeader;
import io.floci.aws.services.apigateway.ApiGatewayService.StageWithResponseCache;
import io.floci.aws.services.apigateway.StageResponseCache.CachedResponse;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.ApiKey;
import io.floci.aws.services.apigateway.model.GatewayResponse;
import io.floci.aws.services.apigateway.model.GatewayResponseType;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.IntegrationResponse;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.apigateway.model.UsagePlan;
import io.floci.aws.services.apigateway.model.UsagePlanKey;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.IntegrationSubtype;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.proxy.AwsServiceIntegrationMapper;
import io.floci.aws.services.apigatewayv2.proxy.CloudMapInstanceResolver;
import io.floci.aws.services.apigatewayv2.proxy.ContextValueResolver;
import io.floci.aws.services.apigatewayv2.proxy.HttpApiForwardedHeaders;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.apigatewayv2.proxy.PathTemplateResolver;
import io.floci.aws.services.apigatewayv2.proxy.ResponseParameterMapper;
import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sqs.SqsQueryHandler;
import io.smallrye.common.annotation.Blocking;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

// apigatewayv2.model.Integration (HTTP API) clashes with the imported REST Integration, so it is written in full.

/**
 * Executes API Gateway stage requests, routing them through the configured
 * integration (AWS_PROXY, AWS, HTTP_PROXY, HTTP or MOCK).
 *
 * <p>Endpoint: {@code /{apiId}/{stageName}/{proxy+}}
 *
 * <p>This mirrors the real AWS execute-api URL format:
 * {@code https://{apiId}.execute-api.{region}.amazonaws.com/{stageName}/{path}}
 */
@ApplicationScoped
@Path("/execute-api/{apiId}/{stageName}")
@Produces(MediaType.WILDCARD)
public class ApiGatewayExecuteController {

    private static final Logger LOG = Logger.getLogger(ApiGatewayExecuteController.class);
    // Request validation's JSON Schema library takes Jackson 2 trees.
    private static final com.fasterxml.jackson.databind.ObjectMapper SCHEMA_TREES =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final String DEFAULT_STAGE = "$default";
    private static final int EXECUTE_API_PREFIX_SEGMENTS = 2;
    private static final Set<String> V2_TEXT_CONTENT_TYPES = Set.of(
            MediaType.TEXT_PLAIN,
            MediaType.TEXT_HTML,
            "text/csv",
            MediaType.TEXT_XML,
            MediaType.APPLICATION_JSON,
            MediaType.APPLICATION_XML,
            "application/javascript",
            "application/graphql");

    private final ApiGatewayService apiGatewayService;
    private final CognitoUserPoolAuthorizer cognitoAuthorizer;
    private final ApiGatewayV2Service apiGatewayV2Service;
    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final Configuration jsonPathConfiguration;
    private final VtlTemplateEngine vtlEngine;
    private final AwsServiceRouter serviceRouter;
    private final WebSocketConnectionManager webSocketConnectionManager;
    private final ElbV2Service elbV2Service;
    private final SqsQueryHandler sqsQueryHandler;
    private final ApiGatewayExecuteRouteContext routeContext;
    private final JwtSignatureVerifier jwtSignatureVerifier;
    private final RequestContext requestContext;
    private final ExecuteApiSigV4Authorizer sigV4Authorizer;
    private final RestLambdaAuthorizer restLambdaAuthorizer;
    private final AuthorizerPolicyEvaluator authorizerPolicyEvaluator;
    private final CloudMapInstanceResolver cloudMapInstanceResolver;
    private final AwsServiceIntegrationMapper awsServiceIntegrationMapper;
    private final HttpProxyInvoker httpProxyInvoker;
    private final ApiGatewayIntegrationAuthorizer integrationAuthorizer;
    private final ExecuteApiResourcePolicy resourcePolicy;
    private final ResponseParameterMapper responseParameterMapper =
            new ResponseParameterMapper(new ContextValueResolver());

    public ApiGatewayExecuteController(ApiGatewayService apiGatewayService, CognitoUserPoolAuthorizer cognitoAuthorizer,
                                       ApiGatewayV2Service apiGatewayV2Service,
                                       LambdaService lambdaService, RegionResolver regionResolver,
                                       ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                       AwsServiceRouter serviceRouter,
                                       WebSocketConnectionManager webSocketConnectionManager,
                                       ElbV2Service elbV2Service,
                                       SqsQueryHandler sqsQueryHandler,
                                       ApiGatewayExecuteRouteContext routeContext,
                                       JwtSignatureVerifier jwtSignatureVerifier,
                                       RequestContext requestContext,
                                       ExecuteApiSigV4Authorizer sigV4Authorizer, RestLambdaAuthorizer restLambdaAuthorizer,
                                       AuthorizerPolicyEvaluator authorizerPolicyEvaluator,
                                       CloudMapInstanceResolver cloudMapInstanceResolver,
                                       HttpProxyInvoker httpProxyInvoker) {
        this(apiGatewayService, cognitoAuthorizer, apiGatewayV2Service, lambdaService, regionResolver, objectMapper,
                vtlEngine, serviceRouter, webSocketConnectionManager, elbV2Service, sqsQueryHandler, routeContext,
                jwtSignatureVerifier, requestContext, sigV4Authorizer, restLambdaAuthorizer,
                authorizerPolicyEvaluator, cloudMapInstanceResolver, httpProxyInvoker, null, null);
    }

    @Inject
    public ApiGatewayExecuteController(ApiGatewayService apiGatewayService, CognitoUserPoolAuthorizer cognitoAuthorizer,
                                       ApiGatewayV2Service apiGatewayV2Service,
                                       LambdaService lambdaService, RegionResolver regionResolver,
                                       ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                       AwsServiceRouter serviceRouter,
                                       WebSocketConnectionManager webSocketConnectionManager,
                                       ElbV2Service elbV2Service,
                                       SqsQueryHandler sqsQueryHandler,
                                       ApiGatewayExecuteRouteContext routeContext,
                                       JwtSignatureVerifier jwtSignatureVerifier,
                                       RequestContext requestContext,
                                       ExecuteApiSigV4Authorizer sigV4Authorizer, RestLambdaAuthorizer restLambdaAuthorizer,
                                       AuthorizerPolicyEvaluator authorizerPolicyEvaluator,
                                       CloudMapInstanceResolver cloudMapInstanceResolver,
                                       HttpProxyInvoker httpProxyInvoker,
                                       ApiGatewayIntegrationAuthorizer integrationAuthorizer,
                                       ExecuteApiResourcePolicy resourcePolicy) {
        this.apiGatewayService = apiGatewayService;
        this.cognitoAuthorizer = cognitoAuthorizer;
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.jsonPathConfiguration = JsonPaths.configuration(objectMapper);
        this.vtlEngine = vtlEngine;
        this.serviceRouter = serviceRouter;
        this.awsServiceIntegrationMapper = new AwsServiceIntegrationMapper(objectMapper);
        this.webSocketConnectionManager = webSocketConnectionManager;
        this.elbV2Service = elbV2Service;
        this.sqsQueryHandler = sqsQueryHandler;
        this.routeContext = routeContext;
        this.jwtSignatureVerifier = jwtSignatureVerifier;
        this.requestContext = requestContext;
        this.sigV4Authorizer = sigV4Authorizer;
        this.restLambdaAuthorizer = restLambdaAuthorizer;
        this.authorizerPolicyEvaluator = authorizerPolicyEvaluator;
        this.cloudMapInstanceResolver = cloudMapInstanceResolver;
        this.httpProxyInvoker = httpProxyInvoker;
        this.integrationAuthorizer = integrationAuthorizer;
        this.resourcePolicy = resourcePolicy;
    }

    /** Matches an ELBv2 listener ARN (ALB {@code app/} or NLB {@code net/}); group 1 = region. */
    static final Pattern ELB_LISTENER_ARN = Pattern.compile(
            "^arn:" + AwsArnUtils.PARTITION_REGEX + ":elasticloadbalancing:([^:]+):[^:]*:listener/(?:app|net)/.+$");

    private record AuthorizerResult(Response errorResponse, String principalId, Map<String, Object> context,
                                    String usageIdentifierKey) {
        AuthorizerResult(Response errorResponse, String principalId, Map<String, Object> context) {
            this(errorResponse, principalId, context, null);
        }
    }

    /**
     * What a gateway-generated error needs in order to render the REST API's gateway response for
     * it: where the request landed and the raw request, for {@code method.request.*},
     * {@code context.*} and {@code stageVariables.*} parameter sources. The resource is null until
     * routing has matched one.
     */
    private record GatewayResponseScope(String region, String apiId, String stageName, Stage stage,
                                        String httpMethod, String path, ApiGatewayResource resource,
                                        HttpHeaders headers, UriInfo uriInfo, byte[] body, ResolvedApiKey apiKey,
                                        ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity) {
        GatewayResponseScope withResource(ApiGatewayResource matched) {
            return new GatewayResponseScope(region, apiId, stageName, stage, httpMethod, path, matched,
                    headers, uriInfo, body, apiKey, iamIdentity);
        }

        GatewayResponseScope withIdentity(ResolvedApiKey key, ExecuteApiSigV4Authorizer.CallerIdentity identity) {
            return new GatewayResponseScope(region, apiId, stageName, stage, httpMethod, path, resource,
                    headers, uriInfo, body, key, identity);
        }
    }

    // ──────────────────────────── @connections API ────────────────────────────

    private static final String CONNECTIONS_PREFIX = "@connections/";

    private boolean isWebSocketConnectionRequest(String apiId, String proxy) {
        if (proxy == null || !proxy.startsWith(CONNECTIONS_PREFIX) || routeContext.isRestApiRoute()) {
            return false;
        }
        return apiGatewayV2Service.hasWebSocketApi(apiId);
    }

    /**
     * The connection a call to the {@code @connections} API names: its path after {@code @connections/}, as the path
     * parameter holds it, unescaped once from the wire. The IAM check names that same id, so a call is checked on the
     * connection it acts on; unescaping it again would act on another than the one checked.
     */
    private static String connectionId(String proxy) {
        return proxy.substring(CONNECTIONS_PREFIX.length());
    }

    /**
     * The answer to a call to a WebSocket API's {@code @connections} API that is refused, or null when it may run.
     * A call through the default execute-api endpoint of an API that disabled it is answered as the endpoint's host
     * answers it ({@link ApiGatewayExecuteApiHostFilter}), {@code 404}, whatever IAM would say: the developer guide
     * disables it "To ensure that clients can access your API only by using a custom domain name", so a call through
     * a custom domain mapped to the API goes on. The developer guide says "These requests use IAM authorization, so
     * you must sign them with Signature Version 4 (SigV4)": with IAM enforcement on, the request's signature is
     * verified as an {@code AWS_IAM} route's, and the signing caller's own policies must allow the action the generated
     * tables give that API on the call's ARN, in the API's account and Region. A refused call is answered {@code 403}
     * {@code ForbiddenException}, as the API Gateway Management API models it. Nothing is checked with IAM enforcement
     * off.
     */
    private Response connectionsRefusal(String httpMethod, String apiId, String stageName, String proxy,
                                        HttpHeaders headers, UriInfo uriInfo, byte[] body) {
        if (routeContext.mappedDomain() == null && apiGatewayV2Service.webSocketApiEndpointDisabled(apiId)) {
            return executeApiEndpointDisabled();
        }
        if (resourcePolicy == null || !resourcePolicy.enforces()) {
            return null;
        }
        ExecuteApiSigV4Authorizer.Result signed =
                sigV4Authorizer.authorize(httpMethod, headers, uriInfo, body, routeContext.signedRequestPath());
        if (!signed.authorized()) {
            LOG.debugv("@connections call to API {0} refused: {1} ({2})", apiId, signed.failure(), signed.detail());
            return connectionsForbidden();
        }
        ApiGatewayV2Service.ApiOwner owner = apiGatewayV2Service.findApiOwner(apiId).orElse(null);
        if (owner == null) {
            return connectionsForbidden();
        }
        String refusal = resourcePolicy.connectionsRefusal(regionResolver.partitionForRegion(owner.region()),
                owner.region(), owner.accountId(), apiId, stageName, httpMethod, proxy,
                AccountResolver.SIGV4_SCHEME + " Credential=" + signed.credential());
        if (refusal != null) {
            LOG.debugv("@connections call to API {0} refused: {1}", apiId, refusal);
            return connectionsForbidden();
        }
        return null;
    }

    /** The answer to a call through the default execute-api endpoint of an API that disabled it. */
    private Response executeApiEndpointDisabled() {
        return Response.status(Response.Status.NOT_FOUND)
                .entity(jsonMessage("Not Found"))
                .type(MediaType.APPLICATION_JSON).build();
    }

    private static Response connectionsForbidden() {
        return Response.status(403)
                .entity(new AwsErrorResponse("ForbiddenException", "Forbidden"))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * Whether the connection is one of the API and stage the call names: a client connects to a stage of an API, and
     * the developer guide builds a connection's callback URL from that API's domain and that stage. Another API's or
     * another stage's connection is answered as an unknown one, {@code 410} {@code GoneException}, so a caller allowed
     * on one API or stage cannot manage another's connections through it.
     */
    private boolean connectionOf(String apiId, String stageName, String connectionId) {
        ConnectionInfo info = webSocketConnectionManager.getConnectionInfo(connectionId);
        return info != null && apiId.equals(info.getApiId()) && stageName.equals(info.getStageName());
    }

    private static Response connectionGone() {
        return Response.status(410)
                .entity(new AwsErrorResponse("GoneException", "GoneException"))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /** Maximum payload size for @connections POST (128 KB, matching AWS limit). */
    private static final int MAX_CONNECTIONS_PAYLOAD_BYTES = 128 * 1024;

    private Response handlePostToConnection(String connectionId, byte[] body) {
        if (body != null && body.length > MAX_CONNECTIONS_PAYLOAD_BYTES) {
            return Response.status(413)
                    .entity(new AwsErrorResponse("PayloadTooLargeException", "Payload too large"))
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }
        try {
            webSocketConnectionManager.sendMessage(connectionId, new String(body, StandardCharsets.UTF_8));
            return Response.ok().build();
        } catch (IllegalStateException e) {
            return connectionGone();
        }
    }

    private Response handleGetConnectionInfo(String connectionId) {
        ConnectionInfo info = webSocketConnectionManager.getConnectionInfo(connectionId);
        if (info == null) {
            return connectionGone();
        }
        String connectedAt = Instant.ofEpochMilli(info.getConnectedAt()).toString();
        String lastActiveAt = Instant.ofEpochMilli(info.getLastActiveAt()).toString();
        String sourceIp = info.getSourceIp() != null ? info.getSourceIp() : "127.0.0.1";
        String userAgent = info.getUserAgent() != null ? info.getUserAgent() : "";
        String responseBody = String.format(
                "{\"connectedAt\":\"%s\",\"lastActiveAt\":\"%s\",\"identity\":{\"sourceIp\":\"%s\",\"userAgent\":\"%s\"}}",
                connectedAt, lastActiveAt, sourceIp, userAgent);
        return Response.ok(responseBody).type(MediaType.APPLICATION_JSON).build();
    }

    private Response handleDeleteConnection(String connectionId) {
        try {
            webSocketConnectionManager.closeConnection(connectionId);
            return Response.noContent().build();
        } catch (IllegalStateException e) {
            return connectionGone();
        }
    }

    @GET
    @Blocking
    @Path("/{proxy: .*}")
    public Response handleGet(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                              @PathParam("apiId") String apiId,
                              @PathParam("stageName") String stageName,
                              @PathParam("proxy") String proxy) {
        if (isWebSocketConnectionRequest(apiId, proxy)) {
            Response refused = connectionsRefusal("GET", apiId, stageName, proxy, headers, uriInfo, null);
            if (refused != null) {
                return refused;
            }
            String connectionId = connectionId(proxy);
            return connectionOf(apiId, stageName, connectionId) ? handleGetConnectionInfo(connectionId)
                    : connectionGone();
        }
        return dispatch("GET", apiId, stageName, proxy, headers, uriInfo, null);
    }

    /**
     * A {@code HEAD} is a method of its own to AWS, so it is dispatched as one: the route or method
     * defined for {@code HEAD} matches, an {@code AWS_IAM} signature is verified against
     * {@code HEAD}, and a proxy integration is called with it. Left without a handler, JAX-RS answers
     * it by running the {@code @GET} one, which does all three as {@code GET}. The {@code @connections}
     * API is not a route a verb can be declared on, so it keeps going through the {@code @GET} handler,
     * which is the branch that serves the connection list; dispatched as a route it would reach the
     * API's {@code $default} route and call an integration for a path AWS never routes from.
     */
    @HEAD
    @Blocking
    @Path("/{proxy: .*}")
    public Response handleHead(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                               @PathParam("apiId") String apiId,
                               @PathParam("stageName") String stageName,
                               @PathParam("proxy") String proxy) {
        if (isWebSocketConnectionRequest(apiId, proxy)) {
            return handleGet(headers, uriInfo, apiId, stageName, proxy);
        }
        return dispatch("HEAD", apiId, stageName, proxy, headers, uriInfo, null);
    }

    @POST
    @Blocking
    @Path("/{proxy: .*}")
    public Response handlePost(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                               @PathParam("apiId") String apiId,
                               @PathParam("stageName") String stageName,
                               @PathParam("proxy") String proxy,
                               byte[] body) {
        if (isWebSocketConnectionRequest(apiId, proxy)) {
            Response refused = connectionsRefusal("POST", apiId, stageName, proxy, headers, uriInfo, body);
            if (refused != null) {
                return refused;
            }
            String connectionId = connectionId(proxy);
            return connectionOf(apiId, stageName, connectionId) ? handlePostToConnection(connectionId, body)
                    : connectionGone();
        }
        return dispatch("POST", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @PUT
    @Blocking
    @Path("/{proxy: .*}")
    public Response handlePut(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                              @PathParam("apiId") String apiId,
                              @PathParam("stageName") String stageName,
                              @PathParam("proxy") String proxy,
                              byte[] body) {
        return dispatch("PUT", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @DELETE
    @Blocking
    @Path("/{proxy: .*}")
    public Response handleDelete(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                 @PathParam("apiId") String apiId,
                                 @PathParam("stageName") String stageName,
                                 @PathParam("proxy") String proxy,
                                 byte[] body) {
        if (isWebSocketConnectionRequest(apiId, proxy)) {
            Response refused = connectionsRefusal("DELETE", apiId, stageName, proxy, headers, uriInfo, body);
            if (refused != null) {
                return refused;
            }
            String connectionId = connectionId(proxy);
            return connectionOf(apiId, stageName, connectionId) ? handleDeleteConnection(connectionId)
                    : connectionGone();
        }
        return dispatch("DELETE", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @PATCH
    @Blocking
    @Path("/{proxy: .*}")
    public Response handlePatch(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                @PathParam("apiId") String apiId,
                                @PathParam("stageName") String stageName,
                                @PathParam("proxy") String proxy,
                                byte[] body) {
        return dispatch("PATCH", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @OPTIONS
    @Blocking
    @Path("/{proxy: .*}")
    public Response handleOptions(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                  @PathParam("apiId") String apiId,
                                  @PathParam("stageName") String stageName,
                                  @PathParam("proxy") String proxy,
                                  byte[] body) {
        return dispatch("OPTIONS", apiId, stageName, proxy, headers, uriInfo, body);
    }

    // ──────────────────────────── Core dispatch ────────────────────────────

    Response dispatch(String httpMethod, String apiId, String stageName,
                              String proxy, HttpHeaders headers, UriInfo uriInfo, byte[] body) {
        String region = regionResolver.resolveRegion(headers);
        ApiGatewayService.CustomDomainRoute mappedDomain = routeContext.mappedDomain();
        if (mappedDomain != null) {
            region = mappedDomain.region();
            requestContext.setAccountId(mappedDomain.accountId());
            requestContext.applyRegion(region, regionResolver);
        }
        String httpApiRegion = routeContext.httpApiRegion();
        if (httpApiRegion != null) {
            Optional<ApiGatewayV2Service.ApiOwner> owner = mappedDomain == null
                    ? apiGatewayV2Service.findApiOwner(apiId) : Optional.empty();
            if (owner.isPresent()) {
                applyApiOwnerContext(owner.get());
                httpApiRegion = owner.get().region();
            }
            return dispatchV2(httpMethod, apiId, stageName, proxy, headers, uriInfo, body, httpApiRegion);
        }

        String preferredRegion = region;
        // True for SigV4-unsigned requests, and also for requests whose Authorization header
        // isn't a SigV4 credential at all (e.g. a Cognito bearer JWT) - resolveRegion silently
        // fell back to defaultRegion in both cases, so the resolved region is a guess.
        boolean regionUnresolved = regionResolver.resolveRegionFromAuthOrNull(
                headers == null ? null : headers.getHeaderString("Authorization")) == null;
        Optional<ApiGatewayService.ApiOwner> restOwner = mappedDomain == null
                ? apiGatewayService.findRestApiOwner(apiId,
                        regionUnresolved ? null : requestContext.getAccountId(), region) : Optional.empty();
        if (restOwner.isPresent()) {
            requestContext.setAccountId(restOwner.get().accountId());
            if (regionUnresolved) {
                region = restOwner.get().region();
                requestContext.applyRegion(region, regionResolver);
            }
        }
        if (regionUnresolved && mappedDomain == null) {
            region = apiGatewayService.resolveRestApiRegion(region, apiId);
        }

        try {
            RestApi restApi = apiGatewayService.getRestApi(region, apiId);
            if (mappedDomain == null && restApi.isDisableExecuteApiEndpoint()) {
                return Response.status(403).entity(jsonMessage("Forbidden")).type(MediaType.APPLICATION_JSON).build();
            }
        } catch (AwsException restApiError) {
            if (mappedDomain != null) {
                return Response.status(restApiError.getHttpStatus())
                        .entity(jsonMessage(restApiError.getMessage()))
                        .type(MediaType.APPLICATION_JSON).build();
            }
            Optional<ApiGatewayV2Service.ApiOwner> owner = apiGatewayV2Service.findApiOwner(apiId);
            if (owner.isPresent()) {
                applyApiOwnerContext(owner.get());
                return dispatchV2(httpMethod, apiId, stageName, proxy, headers, uriInfo, body, owner.get().region());
            }

            String v2Region = apiGatewayV2Service.resolveApiRegion(preferredRegion, apiId);
            try {
                apiGatewayV2Service.getApi(v2Region, apiId);
                return dispatchV2(httpMethod, apiId, stageName, proxy, headers, uriInfo, body, v2Region);
            } catch (AwsException ignored) {
                routeContext.routeToRestApi();
                return Response.status(restApiError.getHttpStatus())
                        .entity(jsonMessage(restApiError.getMessage()))
                        .type(MediaType.APPLICATION_JSON).build();
            }
        }

        routeContext.routeToRestApi();
        StageWithResponseCache resolved;
        try {
            resolved = apiGatewayService.stageWithResponseCache(region, apiId, stageName);
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus())
                    .entity(jsonMessage(e.getMessage()))
                    .type(MediaType.APPLICATION_JSON).build();
        }
        Stage stage = resolved.stage();

        String path = "/" + (proxy == null ? "" : proxy);
        GatewayResponseScope scope = new GatewayResponseScope(region, apiId, stageName, stage, httpMethod, path,
                null, headers, uriInfo, body, null, null);

        // Find matching resource and method
        List<ApiGatewayResource> resources = apiGatewayService.getResources(region, apiId);
        List<ApiGatewayResource> matchedResources = matchResources(resources, path);
        if (matchedResources.isEmpty()) {
            return restNoMatch(scope);
        }

        ApiGatewayResource matched = null;
        MethodConfig method = null;
        // Candidates are ordered most specific first (see matchResources). AWS picks the most
        // specific resource that can serve the method, so one declaring methods but not this
        // one yields to a less specific sibling that declares it: /users/me carrying only PATCH
        // does not hide GET /users/{userId}, and /devices carrying only POST falls through to
        // GET /{proxy+}. The request is refused only when no candidate declares the method.
        for (ApiGatewayResource r : matchedResources) {
            Map<String, MethodConfig> resourceMethods = r.getResourceMethods();
            if (resourceMethods == null || resourceMethods.isEmpty()) {
                continue;
            }

            MethodConfig m = resourceMethods.get(httpMethod.toUpperCase());
            if (m == null) {
                m = resourceMethods.get("ANY");
            }
            if (m != null) {
                matched = r;
                method = m;
                break;
            }
        }

        if (matched == null) {
            return restNoMatch(scope);
        }
        scope = scope.withResource(matched);

        // 1. Authorizer. With apiKeySource AUTHORIZER the x-api-key header is not read: the key is
        // the usageIdentifierKey the Lambda authorizer returns, resolved once it has run.
        boolean keyFromAuthorizer = apiGatewayService.getRestApi(region, apiId).readsApiKeyFromAuthorizer();
        ResolvedApiKey resolvedApiKey = keyFromAuthorizer ? null
                : resolveApiKey(region, apiId, stageName, headers.getHeaderString("x-api-key"));

        // AWS_IAM is verified before the CUSTOM authorizer path because it gates the request on the
        // caller's signature rather than on a Lambda's verdict, and a method carries one
        // authorizationType, so at most one of the two branches applies.
        ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity = null;
        String verifiedCredential = null;
        if ("AWS_IAM".equalsIgnoreCase(method.getAuthorizationType())) {
            ExecuteApiSigV4Authorizer.Result iamResult =
                    sigV4Authorizer.authorize(httpMethod, headers, uriInfo, body, routeContext.signedRequestPath());
            if (!iamResult.authorized()) {
                return restIamRejection(scope, iamResult);
            }
            iamIdentity = iamResult.identity();
            verifiedCredential = iamResult.credential();
        }

        scope = scope.withIdentity(resolvedApiKey, iamIdentity);
        String policyRefusal = resourcePolicyRefusal(region, apiId, stageName, httpMethod, path, method,
                verifiedCredential);
        if (policyRefusal != null) {
            return resourcePolicyDenied(scope, policyRefusal);
        }
        AuthorizerResult authorizerResult = invokeAuthorizer(scope, region, apiId, stageName, httpMethod, path, matched.getPath(), matched.getId(), stage, method, headers, uriInfo, resolvedApiKey);
        if (authorizerResult.errorResponse() != null) return authorizerResult.errorResponse();
        if (keyFromAuthorizer) {
            resolvedApiKey = resolveApiKey(region, apiId, stageName, authorizerResult.usageIdentifierKey());
            scope = scope.withIdentity(resolvedApiKey, iamIdentity);
        }

        // API Gateway checks the API key requirement after authorization but before request
        // validation and throttling. resolvedApiKey is null when the key is missing or matches
        // no enabled key linked to this (apiId, stage) through a usage plan.
        if (method.isApiKeyRequired() && resolvedApiKey == null) {
            return gatewayResponse(scope, GatewayResponseType.INVALID_API_KEY, 403, "Forbidden");
        }
        // Measured: a key of the stage's usage plan is metered on every method, whether or not it
        // requires one, and before request validation, so a call that then fails it still counts.
        if (resolvedApiKey != null) {
            GatewayResponseType refusal = apiGatewayService.meterApiKeyCall(region, resolvedApiKey.usagePlanId(),
                    resolvedApiKey.id());
            if (refusal != null) {
                return gatewayResponse(scope, refusal, 429,
                        refusal == GatewayResponseType.THROTTLED ? "Too Many Requests" : "Limit Exceeded");
            }
        }

        // 2. Request validation
        Response validationResponse = validateRequest(scope, region, apiId, method, headers, uriInfo, body,
                matched.getPath(), path);
        if (validationResponse != null) return validationResponse;

        Integration integration = method.getMethodIntegration();
        if (integration == null) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500, "No integration configured");
        }

        LOG.debugv("execute-api: {0} {1}/{2}{3} → {4}", httpMethod, apiId, stageName, path,
                integration.getType());

        // An OpenAPI import whose x-amazon-apigateway-integration omits "type" leaves this null;
        // report it rather than failing with an NPE inside the switch.
        String integrationType = integration.getType();
        if (integrationType == null || integrationType.isBlank()) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                    "No integration type configured");
        }

        Response vpcLinkError = validateVpcLink(scope, region, integration);
        if (vpcLinkError != null) return vpcLinkError;

        MethodSetting methodSetting = stage != null ? methodSettingFor(stage, matched.getPath(), httpMethod) : null;
        String cacheKey = cacheKeyFor(scope, stage, methodSetting, matched, path, integration, authorizerResult);
        Map<String, CachedResponse> stageCache = cacheKey == null ? null : resolved.responseCache();
        if (stageCache != null) {
            CachedResponse cached = stageCache.get(cacheKey);
            if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
                LOG.debugv("execute-api: cache hit for {0} {1}/{2}{3}", httpMethod, apiId, stageName, path);
                return fromCache(cached);
            }
            stageCache.remove(cacheKey);
        }

        Response response = switch (integrationType.toUpperCase(Locale.ROOT)) {
            case "AWS_PROXY" -> invokeProxy(scope, region, apiId, httpMethod, path, proxy, stageName,
                    matched, stage, integration, headers, uriInfo, body, authorizerResult, resolvedApiKey,
                    iamIdentity, verifiedCredential);
            case "AWS" -> invokeAwsIntegration(scope, region, httpMethod, path, stageName,
                    matched, integration, headers, uriInfo, body, authorizerResult, iamIdentity, verifiedCredential);
            case "HTTP_PROXY" -> invokeHttpProxy(scope, apiId, httpMethod, path, stageName,
                    matched, integration, headers, uriInfo, body, authorizerResult, iamIdentity);
            case "HTTP" -> invokeHttpIntegration(scope, region, apiId, httpMethod, path, stageName,
                    matched, integration, headers, uriInfo, body, authorizerResult);
            case "MOCK" -> invokeMock(scope, region, httpMethod, path, stageName,
                    matched, integration, headers, uriInfo, body, authorizerResult);
            default -> gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                    "Unsupported integration type: " + integration.getType());
        };

        // Only successful responses are cached — AWS does not serve an error from the cache.
        if (stageCache != null && response.getStatus() < 400) {
            stageCache.put(cacheKey, snapshotForCache(response, methodSetting.getCacheTtlInSeconds()));
        }
        return response;
    }

    /**
     * The message this call is refused with, or null when it may run: by the REST API's resource policy, and on a
     * method that authenticated its caller by signature by the caller's own policies as well, which alone decide for
     * an API without a resource policy. The policy is asked about a method that authenticated its caller by
     * signature, and about one that authenticates nobody, whose caller is anonymous even when the request is signed;
     * a method behind a Lambda or Cognito authorizer is left to that authorizer. The method's ARN names the verb of
     * the request, also on an {@code ANY} method.
     * {@code verifiedCredential} is the credential the signature check of an {@code AWS_IAM} method verified, the
     * only caller the policy is asked about: the request is not read for one again.
     */
    private String resourcePolicyRefusal(String region, String apiId, String stageName, String httpMethod,
                                         String path, MethodConfig method, String verifiedCredential) {
        if (resourcePolicy == null) {
            return null;
        }
        String authorizationType = method.getAuthorizationType();
        boolean signed = "AWS_IAM".equalsIgnoreCase(authorizationType);
        if (!signed && authorizationType != null && !"NONE".equalsIgnoreCase(authorizationType)) {
            return null;
        }
        return resourcePolicy.refusal(buildMethodArn(region, apiId, stageName, httpMethod, path),
                signed ? AccountResolver.SIGV4_SCHEME + " Credential=" + verifiedCredential : null);
    }

    /**
     * A call the resource policy refused, as API Gateway answers it: 403 {@code AccessDeniedException} with the
     * refusal under {@code Message}, unless the API customised its {@code ACCESS_DENIED} gateway response.
     */
    private Response resourcePolicyDenied(GatewayResponseScope scope, String refusal) {
        Response fallback = Response.status(403)
                .entity(objectMapper.createObjectNode().put("Message", refusal).toString())
                .type(MediaType.APPLICATION_JSON)
                .build();
        return gatewayResponseOr(fallback, scope, GatewayResponseType.ACCESS_DENIED, refusal, null);
    }

    private void applyApiOwnerContext(ApiGatewayV2Service.ApiOwner owner) {
        requestContext.setAccountId(owner.accountId());
        requestContext.applyRegion(owner.region(), regionResolver);
    }

    // ──────────────────────────── AWS_PROXY ────────────────────────────

    private Response invokeProxy(GatewayResponseScope scope, String region, String apiId, String httpMethod,
                                 String path, String proxy,
                                 String stageName, ApiGatewayResource resource,
                                 Stage stage,
                                 Integration integration, HttpHeaders headers,
                                 UriInfo uriInfo, byte[] body,
                                 AuthorizerResult authorizerResult, ResolvedApiKey resolvedApiKey,
                                 ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity,
                                 String verifiedCredential) {
        String functionName = functionNameFromUri(integration.getUri());
        if (functionName == null) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                    "Cannot resolve function from URI: " + integration.getUri());
        }
        if (!apiGatewayMayInvoke(integration, stage, functionName, region, apiId, stageName, httpMethod, path,
                verifiedCredential)) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500, "Internal server error");
        }

        String requestId = routeContext.requestId(headers);
        String eventJson = buildProxyEvent(region, apiId, httpMethod, path, resource.getPath(),
                resource.getId(), stageName, stage, headers, uriInfo, body, requestId,
                authorizerResult.principalId(), authorizerResult.context(), resolvedApiKey, iamIdentity);

        try {
            InvokeResult result = lambdaService.invokeTarget(region, functionName, eventJson.getBytes(),
                    InvocationType.RequestResponse);
            Response response = buildProxyResponse(result, false);
            if (response.getStatus() == 502 && isGatewayGeneratedProxyFailure(result)) {
                // A function error or a payload that is not a proxy response is answered by the
                // gateway itself, so a configured INTEGRATION_FAILURE / DEFAULT_5XX shapes it.
                return gatewayResponseOr(response, scope, GatewayResponseType.INTEGRATION_FAILURE,
                        "Internal server error", null);
            }
            return response;
        } catch (AwsException e) {
            if (e.getHttpStatus() == 404) {
                return gatewayResponse(scope, GatewayResponseType.INTEGRATION_FAILURE, 404,
                        "Function not found: " + functionName);
            }
            throw e;
        }
    }

    // ──────────────────────────── HTTP_PROXY ────────────────────────────

    /**
     * Forwards the request to an arbitrary HTTP backend and relays that backend's response.
     *
     * <p>HTTP_PROXY is a passthrough: AWS applies neither request templates nor integration-response
     * selection to it, so the backend's status, headers and body come back untouched — including
     * error statuses, which must not be remapped into a gateway error. Only
     * {@code integration.request.*} parameter mapping applies on the way out.
     */
    private Response invokeHttpProxy(GatewayResponseScope scope, String apiId, String httpMethod, String path,
                                     String stageName, ApiGatewayResource resource,
                                     Integration integration, HttpHeaders headers,
                                     UriInfo uriInfo, byte[] body,
                                     AuthorizerResult authorizerResult,
                                     ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity) {
        String uri = integration.getUri();
        if (uri == null || uri.isBlank()) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                    "No integration URI configured");
        }

        String requestId = routeContext.requestId(headers);
        Map<String, Object> mappingContext = httpRequestMappingContext(scope, requestId, authorizerResult);

        // Two views of the same inbound data. The multi-value maps are what gets forwarded: a
        // proxy integration passes the request through, so "?tag=a&tag=b" has to arrive as two
        // tag parameters and not as "tag=a,b". The joined single-value maps are only the lookup
        // surface for method.request.* parameter mapping, which resolves to one value in AWS too.
        Map<String, List<String>> multiValueHeaders = integrationRequestHeaders(headers, iamIdentity);
        Map<String, String> headerMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : headers.getRequestHeaders().entrySet()) {
            if (e.getValue().isEmpty()) continue;
            headerMap.put(e.getKey(), String.join(",", e.getValue()));
        }
        Map<String, List<String>> multiValueQuery = new LinkedHashMap<>();
        Map<String, String> queryMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : ResteasyRequests.queryParameters(uriInfo).entrySet()) {
            if (e.getValue().isEmpty()) continue;
            multiValueQuery.put(e.getKey(), List.copyOf(e.getValue()));
            queryMap.put(e.getKey(), String.join(",", e.getValue()));
        }
        ForwardedPathParams pathParams = forwardedPathParams(resource, path, uriInfo);

        HttpRequestParameters mapped = mapHttpRequestParameters(scope, integration, mappingContext,
                pathParams.decoded(), pathParams.raw(), multiValueHeaders, multiValueQuery);
        Map<String, String> outHeaders = joinedParameterValues(mapped.headers());
        Map<String, String> outQuery = joinedParameterValues(mapped.query());
        Map<String, String> outPath = mapped.path();
        multiValueHeaders = mapped.headers();
        multiValueQuery = mapped.query();

        // HttpProxyInvoker speaks the v2 integration model. The REST parameter mapping above is
        // already folded into the header/query/path maps, so this adapter deliberately carries no
        // requestParameters of its own — leaving them set would re-apply them under v2 semantics.
        io.floci.aws.services.apigatewayv2.model.Integration target =
                new io.floci.aws.services.apigatewayv2.model.Integration();
        target.setIntegrationType("HTTP_PROXY");
        target.setIntegrationUri(uri);
        target.setIntegrationMethod(integration.getHttpMethod());

        io.floci.aws.services.apigatewayv2.proxy.RequestContext ctx =
                new io.floci.aws.services.apigatewayv2.proxy.RequestContext(
                        apiId, stageName, httpMethod, path,
                        outPath.getOrDefault("proxy", ""), resource.getPath(),
                        requestId,
                        routeContext.sourceIp(),
                        outHeaders, outQuery, outPath, body,
                        Map.of(), Map.of(),
                        multiValueHeaders, multiValueQuery, mapped.rawPath());

        LOG.debugv("execute-api: {0} {1}/{2}{3} → HTTP_PROXY {4}",
                httpMethod, apiId, stageName, path, uri);

        io.floci.aws.services.apigatewayv2.proxy.ProxyResult result =
                httpProxyInvoker.invoke(target, ctx, proxyOptions(scope, integration));

        Response.ResponseBuilder rb = Response.status(result.statusCode());
        if (result.body() != null) rb.entity(result.body());
        if (result.headers() != null) {
            // One header line per value, so a backend that sent two Set-Cookie headers relays as
            // two. Joining them would be lossy: a cookie's Expires attribute contains a comma.
            for (Map.Entry<String, List<String>> e : result.headers().entrySet()) {
                for (String value : e.getValue()) {
                    rb.header(e.getKey(), value);
                }
            }
        }
        return rb.build();
    }

    // ──────────────────────────── Response caching ────────────────────────────

    /**
     * The cache key for this request, or {@code null} when caching does not apply. AWS caches only
     * when the stage has a cache cluster <em>and</em> {@code setting}, the method's or the wildcard
     * entry's, enables caching with a TTL above 0: "TTL=0 means caching is disabled", as the caching
     * guide says. The key is the integration's {@code cacheNamespace} plus the values of its
     * {@code cacheKeyParameters}, so two requests differing only in an uncached parameter share an
     * entry, which is exactly the behaviour that surprises people in production. A key naming an
     * integration request parameter takes the value the integration's mapping gives it, whatever its source.
     *
     * <p>Nothing identifying the resource goes into the key beyond the namespace itself. AWS
     * documents {@code cacheNamespace} as shareable across resources precisely so those resources
     * can return the same cached data; mixing the method and request path back in would mean two
     * resources could never share an entry, which is the setting's whole purpose. The namespace
     * defaults to the resource id, so resources that did not opt into sharing stay separate. Nor does the
     * stage: each stage's cache cluster has its own entries ({@link StageResponseCache}).
     */
    private String cacheKeyFor(GatewayResponseScope scope, Stage stage, MethodSetting setting,
                               ApiGatewayResource resource, String path, Integration integration,
                               AuthorizerResult authorizerResult) {
        if (stage == null || !stage.isCacheClusterEnabled()) {
            return null;
        }
        if (setting == null || !setting.isCachingEnabled() || setting.getCacheTtlInSeconds() <= 0) {
            return null;
        }

        StringBuilder key = new StringBuilder();
        key.append(integration.getCacheNamespace() != null
                ? integration.getCacheNamespace() : resource.getId());
        Map<String, String> mappings = integration.getRequestParameters();
        for (String param : integration.getCacheKeyParameters()) {
            String source = mappings == null ? null : mappings.get(param);
            List<String> values;
            if (source == null) {
                String value = methodRequestValue(param, scope.headers(), scope.uriInfo(), resource.getPath(), path);
                values = value == null ? null : List.of(value);
            } else {
                values = resolveRequestParameter(source, scope, gatewayRequestPathParams(scope),
                        httpRequestMappingContext(scope, routeContext.requestId(scope.headers()), authorizerResult));
            }
            appendCacheKeyParameter(key, param, values);
        }
        return key.toString();
    }

    /**
     * Appends one key parameter so that requests the integration tells apart never share an entry:
     * an absent value leaves out the {@code =}, and each value is percent-encoded before the list is
     * joined with commas, so {@code ?a=x&a=y}, {@code ?a=x%2Cy} and a literal {@code null} stay apart.
     */
    private static void appendCacheKeyParameter(StringBuilder key, String param, List<String> values) {
        key.append('|').append(param);
        if (values != null) {
            key.append('=').append(values.stream()
                    .map(value -> URLEncoder.encode(value, StandardCharsets.UTF_8))
                    .collect(Collectors.joining(",")));
        }
    }

    /**
     * The method's own settings, falling back to the stage-wide wildcard entry. Settings are keyed
     * by the patch path as the client sent it, so the method is found under either the JSON Pointer
     * escaped resource path AWS reports ({@code ~1pets/GET}) or the plain one ({@code pets/GET}).
     */
    private static MethodSetting methodSettingFor(Stage stage, String resourcePath, String httpMethod) {
        Map<String, MethodSetting> settings = stage.getMethodSettings();
        if (resourcePath != null) {
            MethodSetting escaped = settings.get(ApiGatewayService.escapeJsonPointer(resourcePath) + "/" + httpMethod);
            if (escaped != null) {
                return escaped;
            }
            String plain = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
            MethodSetting exact = settings.get(plain + "/" + httpMethod);
            if (exact != null) {
                return exact;
            }
        }
        return settings.get(MethodSetting.STAGE_WIDE_KEY);
    }

    /**
     * The value a request gives the method request parameter {@code param} ({@code method.request.querystring.*},
     * {@code .header.*} or {@code .path.*}), as a cache key and the request validator read it, or null.
     */
    private String methodRequestValue(String param, HttpHeaders headers, UriInfo uriInfo,
                                      String resourcePath, String path) {
        if (param.startsWith("method.request.querystring.")) {
            return ResteasyRequests.queryParameters(uriInfo)
                    .getFirst(param.substring("method.request.querystring.".length()));
        }
        if (param.startsWith("method.request.header.")) {
            return headers.getHeaderString(param.substring("method.request.header.".length()));
        }
        if (param.startsWith("method.request.path.")) {
            return requestPathParams(resourcePath, path).get(param.substring("method.request.path.".length()));
        }
        return null;
    }

    private static CachedResponse snapshotForCache(Response response, int ttlSeconds) {
        Map<String, String> headers = new LinkedHashMap<>();
        response.getStringHeaders().forEach((name, values) -> {
            if (!values.isEmpty()) headers.put(name, values.get(0));
        });
        return new CachedResponse(response.getStatus(), response.getEntity(), headers,
                System.currentTimeMillis() + ttlSeconds * 1000L);
    }

    private static Response fromCache(CachedResponse cached) {
        Response.ResponseBuilder rb = Response.status(cached.status()).entity(cached.entity());
        cached.headers().forEach(rb::header);
        return rb.build();
    }

    // ──────────────────────────── VPC Link ────────────────────────────

    /**
     * Checks that a {@code VPC_LINK} integration names a VPC link that exists and is available,
     * returning an error response when it does not and {@code null} when the request may proceed.
     *
     * <p>Floci has no real VPC, so a valid link routes straight to the integration URI. What this
     * catches is the misconfiguration AWS also rejects: pointing at a link that was deleted or
     * never created, which would otherwise silently behave like a plain internet integration.
     */
    private Response validateVpcLink(GatewayResponseScope scope, String region, Integration integration) {
        if (!"VPC_LINK".equalsIgnoreCase(integration.getConnectionType())) {
            return null;
        }
        String connectionId = integration.getConnectionId();
        if (connectionId != null) {
            Matcher stageVariable = ApiGatewayService.VPC_LINK_STAGE_VARIABLE.matcher(connectionId);
            if (stageVariable.matches()) {
                connectionId = scope.stage().getVariables().get(stageVariable.group(1));
            }
        }
        VpcLinkFailure failure = checkVpcLink(region, connectionId, true);
        if (failure == null) {
            return null;
        }
        if (failure.status() == 500) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500, failure.message());
        }
        return httpApiError(failure.status(), failure.message());
    }

    private record VpcLinkFailure(int status, String message) {
    }

    /**
     * The checks shared by the REST and HTTP API paths: the connection id is present, names an
     * existing link ({@code includeRestLinks} also searches the REST API VPC links), and the link is
     * {@code AVAILABLE}. Returns {@code null} when the request may proceed.
     */
    private VpcLinkFailure checkVpcLink(String region, String connectionId, boolean includeRestLinks) {
        if (connectionId == null || connectionId.isBlank()) {
            return new VpcLinkFailure(500, "VPC_LINK integration is missing a connectionId");
        }
        String status = null;
        if (includeRestLinks) {
            try {
                status = apiGatewayService.getVpcLink(region, connectionId).getStatus();
            } catch (AwsException ignored) {
                // not a REST API VPC link: fall through to the HTTP API links
            }
        }
        if (status == null) {
            try {
                status = apiGatewayV2Service.getVpcLink(region, connectionId).getVpcLinkStatus();
            } catch (AwsException e) {
                LOG.warnv("VPC_LINK integration references unknown link {0} in {1}", connectionId, region);
                return new VpcLinkFailure(502, "Invalid VPC link identifier specified: " + connectionId);
            }
        }
        if (!"AVAILABLE".equalsIgnoreCase(status)) {
            return new VpcLinkFailure(502, "VPC link is not available: " + status);
        }
        return null;
    }

    // ──────────────────────────── Binary payloads ────────────────────────────

    /**
     * True when {@code contentType} matches one of the API's configured {@code binaryMediaTypes}.
     * The charset parameter is ignored when comparing.
     *
     * <p>Entries are compared literally apart from the catch-all <code>*&#47;*</code>, which is the
     * only wildcard AWS documents concretely: "To support all binary media types, specify
     * <code>*&#47;*</code>." A subtype wildcard such as {@code image/*} is not expanded, because
     * nothing in the AWS documentation says API Gateway treats it as a pattern: every example there
     * names one exact media type at a time, and the browser walkthrough tells you to register the
     * concrete {@code image/webp} even though the request's {@code Accept} header carries
     * {@code image/*}.
     *
     * @see <a href="https://docs.aws.amazon.com/apigateway/latest/developerguide/api-gateway-payload-encodings-configure-with-console.html">Enabling binary support using the console</a>
     */
    private boolean isBinaryMediaType(String region, String apiId, String contentType) {
        if (contentType == null || contentType.isBlank()) return false;
        List<String> binaryTypes;
        try {
            binaryTypes = apiGatewayService.getRestApi(region, apiId).getBinaryMediaTypes();
        } catch (AwsException e) {
            return false;
        }
        if (binaryTypes == null || binaryTypes.isEmpty()) return false;

        String base = contentType.contains(";")
                ? contentType.substring(0, contentType.indexOf(';')).trim() : contentType.trim();
        return binaryTypes.stream().anyMatch(configured -> mediaTypeMatches(configured, base));
    }

    private static boolean mediaTypeMatches(String configured, String contentType) {
        if (configured == null) return false;
        String candidate = configured.trim();
        return "*/*".equals(candidate) || candidate.equalsIgnoreCase(contentType);
    }

    /**
     * The request body as mapping templates should see it. {@code CONVERT_TO_TEXT} base64-encodes a
     * binary payload so it survives being handled as a string; otherwise the bytes are read as UTF-8.
     */
    private static String templateBody(Integration integration, byte[] body, boolean binaryRequest) {
        if (body == null || body.length == 0) return null;
        if (binaryRequest && "CONVERT_TO_TEXT".equalsIgnoreCase(integration.getContentHandling())) {
            return Base64.getEncoder().encodeToString(body);
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    /**
     * The payload actually sent to the backend. {@code CONVERT_TO_BINARY} treats the rendered body
     * as base64 and decodes it; anything else is sent as UTF-8 bytes.
     */
    private static byte[] outgoingPayload(Integration integration, String renderedBody) {
        if (renderedBody == null) return new byte[0];
        if ("CONVERT_TO_BINARY".equalsIgnoreCase(integration.getContentHandling())) {
            try {
                return Base64.getDecoder().decode(renderedBody.trim());
            } catch (IllegalArgumentException e) {
                LOG.debugv("CONVERT_TO_BINARY: body is not valid base64, sending it unchanged");
            }
        }
        return renderedBody.getBytes(StandardCharsets.UTF_8);
    }

    // ──────────────────────────── HTTP (non-proxy) ────────────────────────────

    /**
     * Invokes an arbitrary HTTP backend with VTL request/response mapping applied.
     *
     * <p>Unlike {@code HTTP_PROXY}, a non-proxy {@code HTTP} integration builds its backend request
     * entirely from mapping templates and explicit {@code integration.request.*} parameter
     * mappings — inbound headers and query parameters that were <em>not</em> mapped are not
     * forwarded. The backend's response then runs through the method's integration responses, where
     * {@code selectionPattern} is matched against the backend's HTTP status code.
     * Lambda integrations use error text instead.
     */
    private Response invokeHttpIntegration(GatewayResponseScope scope, String region, String apiId,
                                           String httpMethod, String path,
                                           String stageName, ApiGatewayResource resource,
                                           Integration integration, HttpHeaders headers,
                                           UriInfo uriInfo, byte[] body,
                                           AuthorizerResult authorizerResult) {
        String uri = integration.getUri();
        if (uri == null || uri.isBlank()) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                    "No integration URI configured");
        }

        String requestId = routeContext.requestId(headers);
        Map<String, Object> mappingContext = httpRequestMappingContext(scope, requestId, authorizerResult);
        boolean binaryRequest = isBinaryMediaType(region, apiId,
                headers.getHeaderString(HttpHeaders.CONTENT_TYPE));
        String bodyStr = templateBody(integration, body, binaryRequest);

        Map<String, String> headerMap = new HashMap<>();
        for (Map.Entry<String, List<String>> e : headers.getRequestHeaders().entrySet()) {
            if (!e.getValue().isEmpty()) headerMap.put(e.getKey(), e.getValue().get(0));
        }
        Map<String, String> queryMap = new HashMap<>();
        for (Map.Entry<String, List<String>> e : ResteasyRequests.queryParameters(uriInfo).entrySet()) {
            if (!e.getValue().isEmpty()) queryMap.put(e.getKey(), e.getValue().get(0));
        }
        ForwardedPathParams pathParams = forwardedPathParams(resource, path, uriInfo);
        Map<String, String> pathMap = pathParams.decoded();
        Map<String, String> rawPathMap = pathParams.raw();

        String incomingContentType = headerMap.getOrDefault("Content-Type",
                headerMap.getOrDefault("content-type", "application/json"));

        Map<String, Object> vtlAuthorizerContext = vtlAuthorizerContext(
                authorizerResult.principalId(), authorizerResult.context());

        VtlTemplateEngine.VtlContext vtlCtx = new VtlTemplateEngine.VtlContext(
                bodyStr, headerMap, queryMap, pathMap, stageName, httpMethod,
                resource.getPath(), requestId, regionResolver.getAccountId(), scope.stage().getVariables(),
                vtlAuthorizerContext, httpRequestMappingContext(scope, requestId, authorizerResult));

        // Only explicitly mapped parameters reach the backend — the defining difference from
        // HTTP_PROXY, which seeds the outgoing request with every inbound header and query param.
        HttpRequestParameters mapped = mapHttpRequestParameters(scope, integration, mappingContext,
                pathMap, rawPathMap, Map.of(), Map.of());
        Map<String, String> outHeaders = joinedParameterValues(mapped.headers());
        Map<String, String> outQuery = joinedParameterValues(mapped.query());
        Map<String, String> outPath = mapped.path();

        RequestTemplateResult requestTemplateResult =
                applyRequestTemplates(scope, integration, incomingContentType, bodyStr, vtlCtx);
        if (requestTemplateResult.rejection() != null) return requestTemplateResult.rejection();
        String transformedBody = requestTemplateResult.body();

        // The payload is the rendered template, so the backend is told the media type that template
        // was keyed under — unless a requestParameters mapping already set one explicitly.
        String outgoingContentType = requestTemplateResult.contentType() != null
                ? requestTemplateResult.contentType() : MediaType.APPLICATION_JSON;
        outHeaders.putIfAbsent("Content-Type", outgoingContentType);
        mapped.headers().putIfAbsent("Content-Type", List.of(outgoingContentType));

        // Reuses the HTTP_PROXY transport (hop-by-hop stripping, chunked decoding, 502-on-failure).
        // The non-proxy semantics live in what this hands it: a mapped header/query set and a
        // VTL-rendered body, rather than the inbound request verbatim.
        io.floci.aws.services.apigatewayv2.model.Integration target =
                new io.floci.aws.services.apigatewayv2.model.Integration();
        target.setIntegrationType("HTTP_PROXY");
        target.setIntegrationUri(uri);
        target.setIntegrationMethod(integration.getHttpMethod());

        byte[] payload = outgoingPayload(integration, transformedBody);

        io.floci.aws.services.apigatewayv2.proxy.RequestContext ctx =
                new io.floci.aws.services.apigatewayv2.proxy.RequestContext(
                        apiId, stageName, httpMethod, path,
                        outPath.getOrDefault("proxy", ""), resource.getPath(),
                        requestId, routeContext.sourceIp(),
                        outHeaders, outQuery, outPath, payload,
                        Map.of(), Map.of(), mapped.headers(), mapped.query(), mapped.rawPath());

        LOG.debugv("execute-api: {0} {1}/{2}{3} → HTTP {4}", httpMethod, apiId, stageName, path, uri);

        io.floci.aws.services.apigatewayv2.proxy.ProxyResult result =
                httpProxyInvoker.invoke(target, ctx, proxyOptions(scope, integration));

        String responseBodyStr = result.body() != null
                ? new String(result.body(), StandardCharsets.UTF_8) : "";
        // java.net.http lowercases response header names, so this must be case-insensitive for an
        // integration.response.header.X-Backend-Id mapping to resolve.
        // Non-proxy responses run through integration responses, whose
        // integration.response.header.X mappings resolve to a single value, so the multi-valued
        // backend headers collapse here rather than on the way out of the transport.
        Map<String, String> responseHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (result.headers() != null) {
            result.headers().forEach((name, values) -> responseHeaders.put(name, String.join(",", values)));
        }

        VtlTemplateEngine.VtlContext responseMappingCtx = new VtlTemplateEngine.VtlContext(
                responseBodyStr, headerMap, queryMap, pathMap, stageName, httpMethod,
                resource.getPath(), requestId, regionResolver.getAccountId(), scope.stage().getVariables(),
                vtlAuthorizerContext, httpRequestMappingContext(scope, requestId, authorizerResult));

        // responseHeaders is already case-insensitive, so a plain lookup suffices.
        String defaultContentType =
                responseHeaders.getOrDefault("Content-Type", MediaType.APPLICATION_JSON);

        // For HTTP integrations selectionPattern is matched against the backend's status code.
        return mapIntegrationResponse(integration, String.valueOf(result.statusCode()),
                responseBodyStr, result.body(), result.statusCode(), responseHeaders,
                responseMappingCtx, defaultContentType);
    }

    private boolean isGatewayGeneratedProxyFailure(InvokeResult result) {
        if (result.getFunctionError() != null) {
            return true;
        }
        byte[] payload = result.getPayload();
        if (payload == null || payload.length == 0) {
            return false;
        }
        try {
            return !objectMapper.readTree(payload).isObject();
        } catch (JacksonException e) {
            return true;
        }
    }

    private AuthorizerResult invokeAuthorizer(GatewayResponseScope scope, String region, String apiId, String stageName,
                                              String httpMethod, String requestPath, String resourcePath,
                                              String resourceId,
                                              Stage stage,
                                              MethodConfig method,
                                              HttpHeaders headers, UriInfo uriInfo, ResolvedApiKey resolvedApiKey) {
        String authorizationType = method.getAuthorizationType();
        if ("COGNITO_USER_POOLS".equalsIgnoreCase(authorizationType)) {
            CognitoUserPoolAuthorizer.Result result = cognitoAuthorizer.authorize(region, apiId, method, headers);
            if (result.failure() == CognitoUserPoolAuthorizer.Failure.UNAUTHORIZED) {
                return new AuthorizerResult(gatewayResponse(scope, GatewayResponseType.UNAUTHORIZED, 401,
                        "Unauthorized"), null, null);
            }
            return new AuthorizerResult(null, result.principalId(), result.context());
        }
        if ("CUSTOM".equals(authorizationType)) {
            return invokeLambdaAuthorizer(scope, region, apiId, stageName, httpMethod, requestPath,
                    resourcePath, resourceId, stage, method, headers, uriInfo, resolvedApiKey);
        }
        return new AuthorizerResult(null, null, null);
    }

    private AuthorizerResult invokeLambdaAuthorizer(GatewayResponseScope scope, String region, String apiId,
                                                     String stageName, String httpMethod, String requestPath,
                                                     String resourcePath, String resourceId, Stage stage,
                                                     MethodConfig method, HttpHeaders headers, UriInfo uriInfo,
                                                     ResolvedApiKey resolvedApiKey) {
        if (method.getAuthorizerId() == null) {
            return authorizerError(scope, GatewayResponseType.AUTHORIZER_CONFIGURATION_ERROR, 500);
        }
        try {
            io.floci.aws.services.apigateway.model.Authorizer auth =
                    apiGatewayService.getAuthorizer(region, apiId, method.getAuthorizerId());
            String function = functionNameFromUri(auth.getAuthorizerUri());
            if ((!"TOKEN".equals(auth.getType()) && !"REQUEST".equals(auth.getType()))
                    || function == null || function.isBlank()) {
                return authorizerError(scope, GatewayResponseType.AUTHORIZER_CONFIGURATION_ERROR, 500);
            }
            int ttl = Integer.parseInt(auth.getAuthorizerResultTtlInSeconds());
            String event = toAuthorizerEvent(auth, headers, region, apiId, stageName, httpMethod,
                    requestPath, resourcePath, resourceId, stage, uriInfo, resolvedApiKey);
            List<String> identities = authorizerIdentityValues(scope, auth, event);
            if (("TOKEN".equals(auth.getType()) || ttl > 0) && identities == null) {
                return authorizerError(scope, GatewayResponseType.UNAUTHORIZED, 401);
            }
            RestLambdaAuthorizer.CacheKey key = new RestLambdaAuthorizer.CacheKey(
                    new StageScope(regionResolver.getAccountId(), region, apiId, stageName),
                    stage.getDeploymentId(), auth.getId(), auth.getAuthorizerUri(), auth.getType(),
                    auth.getIdentitySource(), ttl, identities != null ? identities : List.of());
            RestLambdaAuthorizer.Result verified = restLambdaAuthorizer.get(key);
            if (verified == null) {
                try (AuthorizerResultCache.Invocation<RestLambdaAuthorizer.Result> pending =
                             restLambdaAuthorizer.beginInvocation(key)) {
                    InvokeResult invocation = lambdaService.invokeTarget(region, function,
                            event.getBytes(StandardCharsets.UTF_8), InvocationType.RequestResponse);
                    if (invocation.getFunctionError() != null) {
                        return lambdaAuthorizerFailure(scope, invocation);
                    }
                    verified = restLambdaAuthorizer.parse(invocation.getPayload());
                    pending.cache(verified);
                }
            }
            String methodArn = buildMethodArn(region, apiId, stageName, httpMethod, requestPath);
            Map<String, List<String>> conditions = AuthorizerPolicyEvaluator.requestConditions(
                    routeContext.connection(isSecureTransport(uriInfo)));
            if (!restLambdaAuthorizer.permits(verified, methodArn, conditions)) {
                return authorizerError(scope, GatewayResponseType.ACCESS_DENIED, 403);
            }
            return new AuthorizerResult(null, verified.principalId(), verified.context(),
                    verified.usageIdentifierKey());
        } catch (Exception exception) {
            LOG.warnv("Authorizer failure: {0}", exception.getMessage());
            return authorizerError(scope, GatewayResponseType.AUTHORIZER_FAILURE, 500);
        }
    }

    private AuthorizerResult lambdaAuthorizerFailure(GatewayResponseScope scope, InvokeResult invocation) throws IOException {
        JsonNode error = objectMapper.readTree(invocation.getPayload());
        boolean unauthorized = error != null && ("Unauthorized".equals(JsonNodes.asText(error))
                || "Unauthorized".equals(JsonNodes.asText(error.path("errorMessage"))));
        return authorizerError(scope, unauthorized ? GatewayResponseType.UNAUTHORIZED
                : GatewayResponseType.AUTHORIZER_FAILURE, unauthorized ? 401 : 500);
    }

    private AuthorizerResult authorizerError(GatewayResponseScope scope, GatewayResponseType type, int status) {
        String message = switch (type) {
            case UNAUTHORIZED -> "Unauthorized";
            case ACCESS_DENIED -> "User is not authorized to access this resource";
            default -> "Internal server error";
        };
        return new AuthorizerResult(gatewayResponse(scope, type, status, message), null, null);
    }

    private List<String> authorizerIdentityValues(GatewayResponseScope scope,
            io.floci.aws.services.apigateway.model.Authorizer auth, String event) throws IOException {
        if (auth.getIdentitySource() == null || auth.getIdentitySource().isBlank()) {
            return null;
        }
        List<String> identities = new ArrayList<>();
        Map<String, Object> context = "REQUEST".equals(auth.getType())
                ? objectMapper.convertValue(objectMapper.readTree(event).path("requestContext"), MAP_TYPE) : Map.of();
        for (String source : auth.getIdentitySource().split(",", -1)) {
            source = source.trim();
            String value = authorizerIdentityValue(scope, auth.getType(), source, context);
            if (value == null || value.isEmpty()) {
                return null;
            }
            identities.add(value);
        }
        return identities;
    }

    private String authorizerIdentityValue(GatewayResponseScope scope, String type, String source,
                                            Map<String, Object> context) {
        if (source.startsWith("method.request.header.")) {
            return scope.headers().getHeaderString(source.substring("method.request.header.".length()));
        }
        if (!"REQUEST".equals(type)) {
            return null;
        }
        if (source.startsWith("method.request.querystring.")) {
            return ResteasyRequests.queryParameters(scope.uriInfo()).getFirst(source.substring("method.request.querystring.".length()));
        }
        if (source.startsWith("stageVariables.")) {
            return scope.stage().getVariables().get(source.substring("stageVariables.".length()));
        }
        if (source.startsWith("context.")) {
            Object resolved = contextValue(context, source.substring("context.".length()));
            return resolved != null ? resolved.toString() : null;
        }
        return null;
    }

    /**
     * The names of the required request parameters a request lacks, in the order the method lists them, which AWS
     * answers in one message (measured, us-east-1). A query parameter that is absent or empty ({@code ?q},
     * {@code ?q=}) is missing, though one of a single space is not; a header that is absent, empty or only
     * whitespace is missing; and so is a path variable the request leaves empty or the resource does not have.
     */
    private List<String> missingRequiredParameters(Map<String, Boolean> parameters, HttpHeaders headers,
                                                   UriInfo uriInfo, String resourcePath, String requestPath) {
        List<String> missing = new ArrayList<>();
        if (parameters == null) {
            return missing;
        }
        for (Map.Entry<String, Boolean> entry : parameters.entrySet()) {
            String key = entry.getKey();
            String location = ApiGatewayService.REQUEST_PARAMETER_PREFIXES.stream()
                    .filter(key::startsWith).findFirst().orElse(null);
            if (!Boolean.TRUE.equals(entry.getValue()) || location == null) {
                continue;
            }
            String value = methodRequestValue(key, headers, uriInfo, resourcePath, requestPath);
            if (value == null || ("method.request.header.".equals(location) ? value.isBlank() : value.isEmpty())) {
                missing.add(key.substring(location.length()));
            }
        }
        return missing;
    }

    private Response validateRequest(GatewayResponseScope scope, String region, String apiId, MethodConfig method,
                                      HttpHeaders headers, UriInfo uriInfo, byte[] body, String resourcePath,
                                      String requestPath) {
        String validatorId = method.getRequestValidatorId();
        if (validatorId == null) return null;

        io.floci.aws.services.apigateway.model.RequestValidator validator;
        try {
            validator = apiGatewayService.getRequestValidator(region, apiId, validatorId);
        } catch (AwsException e) {
            return null; // Validator not found — skip validation
        }

        // Validate request parameters
        if (validator.isValidateRequestParameters()) {
            List<String> missing = missingRequiredParameters(method.getRequestParameters(), headers, uriInfo,
                    resourcePath, requestPath);
            if (!missing.isEmpty()) {
                return gatewayResponse(scope, GatewayResponseType.BAD_REQUEST_PARAMETERS, 400,
                        "Missing required request parameters: [" + String.join(", ", missing) + "]");
            }
        }

        // Validate request body against model schema
        if (validator.isValidateRequestBody()) {
            Map<String, String> requestModels = method.getRequestModels();
            if (requestModels != null && !requestModels.isEmpty()) {
                MediaType mediaType = ResteasyRequests.mediaType(headers);
                String contentType = mediaType == null ? MediaType.APPLICATION_JSON
                        : mediaType.getType() + "/" + mediaType.getSubtype();
                String modelName = requestModels.get(contentType);
                if (modelName == null) {
                    modelName = requestModels.get("$default");
                }

                if (modelName != null) {
                    try {
                        Map<String, String> models = apiGatewayService.getDeploymentModelSchemas(region, apiId,
                                scope.stage() != null ? scope.stage().getDeploymentId() : null);
                        String schemaStr = models.get(modelName);
                        if (schemaStr != null && !schemaStr.isBlank()) {
                            String bodyStr = body != null ? new String(body, StandardCharsets.UTF_8) : "";
                            if (bodyStr.isBlank()) {
                                return gatewayResponse(scope, GatewayResponseType.BAD_REQUEST_BODY, 400,
                                        "Invalid request body");
                            }
                            JsonNode schemaNode = modelValidationSchema(models, schemaStr);
                            com.fasterxml.jackson.databind.JsonNode bodyNode = SCHEMA_TREES.readTree(bodyStr);

                            JsonSchemaFactory factory =
                                    JsonSchemaFactory.getInstance(
                                            SpecVersion.VersionFlag.V4, builder -> builder.schemaLoaders(
                                                    loaders -> loaders.add(iri -> {
                                                        String prefix = "https://apigateway.amazonaws.com/restapis/" // partition-literal: documented model URI uses this host in every partition
                                                                + apiId + "/models/";
                                                        String reference = iri.toString();
                                                        String referencedSchema = reference.startsWith(prefix)
                                                                ? models.get(reference.substring(prefix.length())) : null;
                                                        if (referencedSchema == null) {
                                                            throw new IllegalArgumentException(
                                                                    "Model reference is not in this deployment");
                                                        }
                                                        return () -> new ByteArrayInputStream(
                                                                modelValidationSchema(models, referencedSchema)
                                                                        .toString().getBytes(StandardCharsets.UTF_8));
                                                    })));
                            JsonSchema schema = factory.getSchema(SCHEMA_TREES.readTree(schemaNode.toString()));
                            Set<ValidationMessage> errors = schema.validate(bodyNode);
                            if (!errors.isEmpty()) {
                                String errorMsg = errors.iterator().next().getMessage();
                                return gatewayResponse(scope, GatewayResponseType.BAD_REQUEST_BODY, 400,
                                        "Invalid request body", errorMsg);
                            }
                        }
                    } catch (Exception e) {
                        return gatewayResponse(scope, GatewayResponseType.BAD_REQUEST_BODY, 400,
                                "Invalid request body");
                    }
                }
            }
        }

        return null;
    }

    private JsonNode modelValidationSchema(Map<String, String> models, String schema) {
        JsonNode root = objectMapper.readTree(schema);
        if (!(root instanceof ObjectNode document)) {
            return root;
        }
        if ((document.has("components") && !document.get("components").isObject())
                || (document.path("components").has("schemas")
                && !document.path("components").get("schemas").isObject())) {
            return root;
        }
        ObjectNode definitions = document.withObject("/components/schemas");
        for (Map.Entry<String, String> model : models.entrySet()) {
            if (!definitions.has(model.getKey())) {
                try {
                    definitions.set(model.getKey(), objectMapper.readTree(model.getValue()));
                } catch (JacksonException ignored) {
                    // An unrelated malformed model must not invalidate this request. If referenced,
                    // its absent definition is rejected by the schema validator itself.
                }
            }
        }
        return root;
    }

    private String toAuthorizerEvent(io.floci.aws.services.apigateway.model.Authorizer auth,
                                     HttpHeaders headers, String region, String apiId, String stageName,
                                     String httpMethod, String requestPath,
                                     String resourcePath, String resourceId, Stage stage, UriInfo uriInfo,
                                     ResolvedApiKey resolvedApiKey) {
        // Recover the trailing slash the JAX-RS {proxy} binding strips, so the authorizer sees
        // the same raw path the Lambda later receives from buildProxyEvent (AWS parity). Path
        // matching and path-parameter extraction keep using the normalized requestPath.
        String preservedPath = preserveTrailingSlash(requestPath, rawRequestPath(uriInfo));

        ObjectNode node = objectMapper.createObjectNode();
        node.put("type", auth.getType());
        // methodArn keeps the normalized path: it is matched against IAM-style policy resources,
        // where a stray trailing slash would silently fail wildcards an authorizer already returns.
        // No AWS behavior was found pinning it either way, so the conservative form wins.
        node.put("methodArn", buildMethodArn(region, apiId, stageName, httpMethod, requestPath));
        if ("TOKEN".equals(auth.getType())) {
            String headerName = auth.getIdentitySource().replace("method.request.header.", "");
            node.put("authorizationToken", headers.getHeaderString(headerName));
        } else if ("REQUEST".equals(auth.getType())) {
            node.put("resource", resourcePath);
            node.put("path", preservedPath);
            node.put("httpMethod", httpMethod);
            putSingleValueHeaders(node, headers.getRequestHeaders());
            putMultiValueHeaders(node, headers.getRequestHeaders());
            putQueryStringParameters(node, uriInfo);
            putMultiValueQueryStringParameters(node, uriInfo);

            Map<String, String> pathParams = requestPathParams(resourcePath, requestPath);
            ObjectNode ppNode = node.putObject("pathParameters");
            if (!pathParams.isEmpty()) {
                pathParams.forEach(ppNode::put);
            }

            Map<String, String> stageVars = stage != null ? stage.getVariables() : null;
            putStageVariables(node, stageVars);

            GatewayContextValues values = gatewayContextValues(apiId, region, headers);
            ObjectNode ctx = node.putObject("requestContext");
            ctx.put("accountId", values.accountId());
            ctx.put("apiId", apiId);
            ctx.put("resourceId", resourceId != null ? resourceId : "");
            ctx.put("resourcePath", resourcePath);
            ctx.put("path", preservedPath);
            ctx.put("httpMethod", httpMethod);
            ctx.put("stage", stageName);
            ctx.put("requestId", routeContext.requestId(headers));
            ctx.put("requestTimeEpoch", values.requestTimeEpoch());
            ctx.put("requestTime", values.requestTime());
            ctx.put("extendedRequestId", values.extendedRequestId());
            ctx.put("domainName", values.domainName());
            ctx.put("domainPrefix", values.domainPrefix());
            ctx.put("protocol", "HTTP/1.1");

            // identity.apiKey / identity.apiKeyId: resolve from usage plans linked to this (apiId, stage)
            ObjectNode identity = ctx.putObject("identity");
            identity.put("sourceIp", routeContext.sourceIp());
            String userAgent = headers.getHeaderString("User-Agent");
            identity.put("userAgent", userAgent != null ? userAgent : "");
            if (resolvedApiKey != null) {
                identity.put("apiKey", resolvedApiKey.value());
                identity.put("apiKeyId", resolvedApiKey.id());
            } else {
                identity.putNull("apiKey");
                identity.putNull("apiKeyId");
            }
            identity.putNull("clientCert"); // null when mTLS is not configured (Floci does not support mTLS)
        }
        return node.toString();
    }

    /**
     * Resolves the API key id and value for a request by matching the key value it carries (the
     * {@code x-api-key} header, or a Lambda authorizer's {@code usageIdentifierKey}) against usage
     * plan keys linked to this (apiId, stageName) pair.
     *
     * <p>Returns {@code null} when the value is missing or does not match any enabled key linked
     * to this (apiId, stage) through a usage plan.
     */
    private ResolvedApiKey resolveApiKey(String region, String apiId, String stageName, String keyValue) {
        if (keyValue == null || keyValue.isBlank()) {
            return null;
        }
        // Find all usage plans that include this (apiId, stage) pair
        for (UsagePlan plan : apiGatewayService.getUsagePlans(region)) {
            boolean planCoversStage = plan.getApiStages().stream()
                    .anyMatch(s -> apiId.equals(s.apiId()) && stageName.equals(s.stage()));
            if (!planCoversStage) continue;
            // Check if any key in this plan matches the header value. The usage plan key holds a copy
            // of the value, so the key itself must still exist and be enabled for the match to count.
            for (UsagePlanKey planKey : apiGatewayService.getUsagePlanKeys(region, plan.getId())) {
                if (!keyValue.equals(planKey.getValue())) {
                    continue;
                }
                if (apiGatewayService.findApiKey(region, planKey.getId())
                        .filter(ApiKey::isEnabled)
                        .isPresent()) {
                    return new ResolvedApiKey(planKey.getId(), planKey.getValue(), plan.getId());
                }
            }
        }
        return null;
    }

    /**
     * The id and value of an API key matched to a request via a usage plan. A REQUEST authorizer
     * resolves {@code GetApiKey} by id (event.requestContext.identity.apiKeyId), while the key
     * value is carried separately under identity.apiKey. The usage plan is the one metering the call.
     */
    private record ResolvedApiKey(String id, String value, String usagePlanId) {}

    private String buildMethodArn(String region, String apiId, String stageName, String httpMethod, String requestPath) {
        String normalizedPath = requestPath == null ? "" : requestPath.replaceFirst("^/", "");
        String arnRegion = region == null ? regionResolver.getDefaultRegion() : region;
        return AwsArnUtils.Arn.of("execute-api", arnRegion, regionResolver.getAccountId(), apiId + "/" + stageName + "/" + httpMethod + "/" + normalizedPath).toString();
    }

    /**
     * Whether API Gateway may invoke {@code functionName} for this request. The
     * source ARN names the API's account, the stage, the request verb and the concrete request path,
     * in the function's Region rather than the API's, as Lambda checks it for a cross-Region API; a
     * function reference without a Region is taken to be in the API's. An integration with
     * {@code credentials} invokes as that role, its {@code ${stageVariables.<name>}} references resolved
     * from the stage; one without is decided by the function policy alone. {@code verifiedCredential} is the
     * credential an {@code AWS_IAM} method verified the signature of, which an integration passing the caller through
     * invokes as.
     */
    private boolean apiGatewayMayInvoke(Integration integration, Stage stage, String functionName, String apiRegion,
                                        String apiId, String stageName, String httpMethod, String requestPath,
                                        String verifiedCredential) {
        if (integrationAuthorizer == null) {
            return true;
        }
        String sourceArn = buildMethodArn(LambdaArnUtils.invokeRegion(functionName, apiRegion), apiId, stageName,
                httpMethod, requestPath);
        AwsArnUtils.Arn source = AwsArnUtils.parse(sourceArn);
        String functionArn = LambdaArnUtils.functionArn(functionName, source.partition(), source.region(),
                source.accountId());
        String credentials = StageVariables.substitute(integration.getCredentials(),
                stage == null ? null : stage.getVariables());
        // The caller-passthrough value means the caller's own identity, and a request carries an identity only
        // once one was authenticated: an AWS_IAM method with a verified signature. On any other method nothing
        // stands behind the value, so the call is decided by the function's own policy, as one with no credentials
        // is. The WebSocket plane, which has no caller at all, decides the same way.
        String caller = IntegrationCaller.of(credentials, verifiedCredential).authorization();
        return integrationAuthorizer.mayInvokeFunction(credentials, functionArn, source.region(), sourceArn,
                source.accountId(), caller);
    }

    /**
     * Why API Gateway may not make this request's call to {@code service}, as
     * {@link ApiGatewayIntegrationAuthorizer#serviceCallRefusal} decides it, or nothing when it may. The source ARN
     * names the API, the stage, the request verb and the concrete request path in the API's Region, and the
     * integration's credentials have the stage's variables resolved. A request without an action is left for the
     * dispatch to refuse. {@code verifiedCredential} is the credential an {@code AWS_IAM} method verified the
     * signature of, which an integration passing the caller through calls as.
     */
    private Optional<ApiGatewayIntegrationAuthorizer.ServiceCallRefusal> serviceCallRefusal(
            GatewayResponseScope scope, Integration integration, String service, String action, SentRequest request,
            String region, String stageName, String httpMethod, String requestPath, String verifiedCredential) {
        if (integrationAuthorizer == null || action == null || action.isBlank()) {
            return Optional.empty();
        }
        String sourceArn = buildMethodArn(region, scope.apiId(), stageName, httpMethod, requestPath);
        String credentials = StageVariables.substitute(integration.getCredentials(),
                scope.stage() == null ? null : scope.stage().getVariables());
        return integrationAuthorizer.serviceCallRefusal(credentials, service, action, request, region, sourceArn,
                AwsArnUtils.parse(sourceArn).accountId(),
                IntegrationCaller.of(credentials, verifiedCredential).authorization());
    }

    /**
     * Extracts function name from integration URI like
     * {@code arn:aws:apigateway:...:lambda:path/2015-03-31/functions/{fnArn}/invocations}.
     * Delegates to {@link LambdaArnUtils#extractFunctionReferenceFromUri(String)}.
     */
    private String functionNameFromUri(String uri) {
        return LambdaArnUtils.extractFunctionReferenceFromUri(uri);
    }

    // Package-private rather than private so a focused unit test can assert the event's wire shape
    // without standing up a Lambda runtime, mirroring the buildV2ProxyEvent tests.
    String buildProxyEvent(String region, String apiId,
                           String httpMethod, String path,
                           String resourcePath, String resourceId,
                           String stageName, Stage stage,
                           HttpHeaders headers, UriInfo uriInfo,
                           byte[] body, String requestId,
                           String principalId, Map<String, Object> authorizerContext,
                           ResolvedApiKey resolvedApiKey,
                           ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity) {
        // The JAX-RS {proxy} binding strips a trailing slash, but a trailing slash is
        // significant in the delivered path (routers treat /x and /x/ as distinct routes).
        // Recover it from the raw request URI for the event path fields. Resource matching
        // continues to use the normalized `path`.
        // AWS passes the path as the caller encoded it: path, requestContext.path and pathParameters keep %2F, %20
        // and the like, undecoded (measured in us-east-1 on 2026-12-20).
        String routedPath = rawRequestPath(uriInfo);
        String rawPath = rawStagelessPath(path, routedPath);
        boolean asReceived = rawPath != null && PathTemplateResolver.pathValueDecodesTo(rawPath, path);
        String requestPath = preserveTrailingSlash(asReceived ? rawPath : path, routedPath);

        ObjectNode event = objectMapper.createObjectNode();
        event.put("resource", resourcePath);
        event.put("path", requestPath);
        event.put("httpMethod", httpMethod);

        Map<String, List<String>> integrationHeaders = integrationRequestHeaders(headers, iamIdentity);
        putSingleValueHeaders(event, integrationHeaders);
        putMultiValueHeaders(event, integrationHeaders);
        putQueryStringParameters(event, uriInfo);
        putMultiValueQueryStringParameters(event, uriInfo);

        // pathParameters come from the matcher, which ran on the normalized path, so the greedy
        // value has no trailing slash on real AWS even when event.path keeps one. They are read off the
        // received path when it matches the resource too: an encoded slash before a literal segment
        // shifts the received segments away from the resource's.
        ObjectNode pathParams = event.putObject("pathParameters");
        boolean receivedMatches = asReceived && receivedPathMatches(resourcePath, rawPath);
        requestPathParams(resourcePath, receivedMatches ? rawPath : path).forEach(pathParams::put);

        Map<String, String> stageVars = stage != null ? stage.getVariables() : null;
        putStageVariables(event, stageVars);

        String arnRegion = region != null ? region : regionResolver.getDefaultRegion();
        GatewayContextValues values = gatewayContextValues(apiId, arnRegion, headers);

        ObjectNode ctx = event.putObject("requestContext");
        ctx.put("accountId", values.accountId());
        ctx.put("apiId", apiId);
        ctx.put("domainName", values.domainName());
        ctx.put("domainPrefix", values.domainPrefix());
        ctx.put("extendedRequestId", values.extendedRequestId());
        ctx.put("httpMethod", httpMethod);
        ctx.put("path", requestPath);
        ctx.put("protocol", "HTTP/1.1");
        ctx.put("requestId", requestId);
        ctx.put("requestTime", values.requestTime());
        ctx.put("requestTimeEpoch", values.requestTimeEpoch());
        ctx.put("resourceId", resourceId != null ? resourceId : "");
        ctx.put("resourcePath", resourcePath);
        ctx.put("stage", stageName);

        // identity — full shape matching AWS proxy event spec.
        // accessKey, accountId, caller, user and userArn carry the verified SigV4 caller on an
        // AWS_IAM method (iamIdentity is non-null only then) and are explicit JSON null otherwise,
        // exactly as AWS renders them. Fields that require auth mechanisms Floci does not implement
        // are always null:
        //   - principalOrgId: AWS Organizations membership is not modelled
        //   - cognitoIdentityId, cognitoIdentityPoolId, cognitoAuthenticationType,
        //     cognitoAuthenticationProvider: only set for COGNITO_USER_POOLS auth (not implemented in v1)
        //   - clientCert: only set when mutual TLS is configured (not supported in Floci)
        // AWS sends these as explicit JSON null (not absent), so we match that wire format.
        ObjectNode identity = ctx.putObject("identity");
        putOrNull(identity, "accessKey", iamIdentity == null ? null : iamIdentity.accessKey());
        putOrNull(identity, "accountId", iamIdentity == null ? null : iamIdentity.accountId());
        putOrNull(identity, "caller", iamIdentity == null ? null : iamIdentity.userId());
        identity.putNull("cognitoAuthenticationProvider");
        identity.putNull("cognitoAuthenticationType");
        identity.putNull("cognitoIdentityId");
        identity.putNull("cognitoIdentityPoolId");
        identity.putNull("principalOrgId");
        identity.put("sourceIp", routeContext.sourceIp());
        putOrNull(identity, "user", iamIdentity == null ? null : iamIdentity.userId());
        String userAgent = headers.getHeaderString("User-Agent");
        identity.put("userAgent", userAgent != null ? userAgent : "");
        putOrNull(identity, "userArn", iamIdentity == null ? null : iamIdentity.userArn());
        identity.putNull("clientCert"); // null when mTLS is not configured (Floci does not support mTLS)
        // apiKey / apiKeyId: use the pre-resolved id and value from usage plan keys linked to this (apiId, stage)
        if (resolvedApiKey != null) {
            identity.put("apiKey", resolvedApiKey.value());
            identity.put("apiKeyId", resolvedApiKey.id());
        } else {
            identity.putNull("apiKey");
            identity.putNull("apiKeyId");
        }

        // authorizer context (set by CUSTOM authorizer)
        if (principalId != null || (authorizerContext != null && !authorizerContext.isEmpty())) {
            ObjectNode authorizerNode = ctx.putObject("authorizer");
            if (principalId != null) {
                authorizerNode.put("principalId", principalId);
            }
            if (authorizerContext != null) {
                authorizerContext.forEach((key, value) -> {
                    if (value instanceof Map<?, ?>) {
                        authorizerNode.set(key, objectMapper.valueToTree(value));
                    } else if (value != null) {
                        authorizerNode.put(key, value.toString());
                    }
                });
            }
        }

        if (body != null && body.length > 0) {
            // A payload whose content type is in the API's binaryMediaTypes must reach the function
            // base64-encoded; reading it as a UTF-8 string corrupts it.
            boolean binary = isBinaryMediaType(region, apiId, headers.getHeaderString(HttpHeaders.CONTENT_TYPE));
            event.put("body", binary
                    ? Base64.getEncoder().encodeToString(body)
                    : new String(body, StandardCharsets.UTF_8));
            event.put("isBase64Encoded", binary);
        } else {
            event.putNull("body");
            event.put("isBase64Encoded", false);
        }

        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize proxy event", e);
        }
    }

    /**
     * The inbound headers a REST integration receives. AWS drops {@code Authorization} on the way
     * to a Lambda or HTTP integration when the method is AWS_IAM ({@code iamIdentity} is non-null
     * only then) or the header carries a SigV4 signature, so a function behind a signed call never
     * sees the caller's signature. Every other header, {@code X-Amz-Date} and
     * {@code X-Amz-Security-Token} included, passes through.
     */
    static Map<String, List<String>> integrationRequestHeaders(HttpHeaders headers,
                                                               ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity) {
        Map<String, List<String>> forwarded = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : headers.getRequestHeaders().entrySet()) {
            if (e.getValue().isEmpty()) {
                continue;
            }
            if (HttpHeaders.AUTHORIZATION.equalsIgnoreCase(e.getKey())
                    && (iamIdentity != null || isSigV4Authorization(e.getValue()))) {
                continue;
            }
            forwarded.put(e.getKey(), e.getValue());
        }
        return forwarded;
    }

    private static boolean isSigV4Authorization(List<String> values) {
        for (String value : values) {
            if (SigV4AuthorizationHeader.parse(value) != null) {
                return true;
            }
        }
        return false;
    }

    // Package-private for unit testing (see ApiGatewayExecuteControllerTest).
    void putSingleValueHeaders(ObjectNode event, Map<String, List<String>> headers) {
        ObjectNode headersNode = event.putObject("headers");
        headers.forEach((name, values) -> {
            // AWS collapses duplicate request headers to the LAST value in the single-value `headers`
            // map (multiValueHeaders keeps every value). Taking the first value diverged from AWS.
            if (!values.isEmpty()) {
                headersNode.put(name, values.get(values.size() - 1));
            }
        });
    }

    void putMultiValueHeaders(ObjectNode event, Map<String, List<String>> headers) {
        ObjectNode mvHeaders = event.putObject("multiValueHeaders");
        headers.forEach((name, values) -> {
            ArrayNode arr = mvHeaders.putArray(name);
            values.forEach(arr::add);
        });
    }

    void putQueryStringParameters(ObjectNode event, UriInfo uriInfo) {
        MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
        if (!queryParams.isEmpty()) {
            ObjectNode qsp = event.putObject("queryStringParameters");
            queryParams.forEach((name, values) -> {
                // AWS collapses a repeated query string parameter to the LAST value in the
                // single-value `queryStringParameters` map, exactly as it does for duplicate
                // headers above; multiValueQueryStringParameters keeps every value in order.
                // Taking the first value diverged from AWS: ?x=1&x=2&x=3 yields "3", not "1".
                if (!values.isEmpty()) qsp.put(name, values.get(values.size() - 1));
            });
        } else {
            event.putNull("queryStringParameters");
        }
    }

    void putMultiValueQueryStringParameters(ObjectNode event, UriInfo uriInfo) {
        MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
        if (!queryParams.isEmpty()) {
            ObjectNode mqsp = event.putObject("multiValueQueryStringParameters");
            queryParams.forEach((name, values) -> {
                ArrayNode arr = mqsp.putArray(name);
                values.forEach(arr::add);
            });
        } else {
            event.putNull("multiValueQueryStringParameters");
        }
    }

    Response buildProxyResponse(InvokeResult result, boolean httpApiV2) {
        return buildProxyResponse(result, httpApiV2, httpApiV2);
    }

    // The Content-Type an HTTP API answers with when the function's result carries a body and no
    // Content-Type header of its own (measured on AWS, eu-west-1, 2026-10-19, in both payload
    // formats). A REST API keeps answering application/json.
    private static final String HTTP_API_DEFAULT_CONTENT_TYPE = "text/plain; charset=utf-8";

    // httpApi selects the HTTP API error response; payloadV2 selects the integration's format 2.0
    // response rules (inference and cookies). An HTTP API integration can still use format 1.0.
    Response buildProxyResponse(InvokeResult result, boolean httpApi, boolean payloadV2) {
        if (httpApi && result.getFunctionError() != null) {
            // An HTTP API never relays the error payload: the client gets AWS's generic message, as
            // a 500 (measured, both payload formats, eu-west-1, 2026-10-19).
            return httpApiError(500, "Internal Server Error");
        }
        if (result.getPayload() == null || result.getPayload().length == 0) {
            return Response.status(result.getFunctionError() != null ? 502 : result.getStatusCode()).build();
        }
        try {
            JsonNode node = objectMapper.readTree(result.getPayload());
            if (payloadV2 && !node.has("statusCode")) {
                // Format 2.0 infers the response when the function's JSON result carries no
                // statusCode: 200, application/json, and the result itself as the body. A string
                // result is the body text; any other result is returned exactly as the function
                // produced it, response-shaped fields included.
                byte[] inferredBody = node.isString()
                        ? node.stringValue(null).getBytes(StandardCharsets.UTF_8)
                        : result.getPayload();
                return Response.status(200).entity(inferredBody).type(MediaType.APPLICATION_JSON).build();
            }
            Boolean base64 = httpApi ? httpApiBase64(node) : Boolean.valueOf(JsonNodes.asBoolean(node.path("isBase64Encoded"), false));
            if (httpApi && (httpApiStatusCode(node) == null || base64 == null
                    || node.path("body").isContainer())) {
                // Measured (eu-west-1, 2026-10-19): an HTTP API answers a response it cannot read
                // with 500 and its generic message, in format 1.0 a result that is not an object with
                // a statusCode, and in either format a statusCode that is not a whole number from 100
                // to 599, though text spelling one ("201") is taken, a body that is an object or a
                // list, and an isBase64Encoded it cannot read as a boolean. A body it says is base64
                // that does not decode reaches the catch below.
                return httpApiError(500, "Internal Server Error");
            }
            int statusCode = httpApi ? httpApiStatusCode(node) : JsonNodes.asInt(node.path("statusCode"), 200);
            if (result.getFunctionError() != null && !node.has("statusCode")) statusCode = 502;

            Response.ResponseBuilder builder = Response.status(statusCode);

            JsonNode respHeaders = node.get("headers");
            if (respHeaders != null && respHeaders.isObject()) {
                respHeaders.properties().iterator().forEachRemaining(e -> builder.header(e.getKey(), JsonNodes.asText(e.getValue())));
            }
            JsonNode multiHeaders = node.get("multiValueHeaders");
            if (multiHeaders != null && multiHeaders.isObject()) {
                multiHeaders.properties().iterator().forEachRemaining(e -> {
                    if (e.getValue().isArray()) e.getValue().forEach(v -> builder.header(e.getKey(), JsonNodes.asText(v)));
                });
            }
            if (payloadV2) {
                JsonNode cookies = node.get("cookies");
                if (cookies != null && cookies.isArray()) {
                    cookies.forEach(cookie -> builder.header(HttpHeaders.SET_COOKIE, JsonNodes.asText(cookie)));
                }
            }

            JsonNode bodyNode = node.get("body");
            if (bodyNode != null && !bodyNode.isNull()) {
                String bodyStr = JsonNodes.asText(bodyNode);
                byte[] bytes = base64 ? Base64.getDecoder().decode(bodyStr) : bodyStr.getBytes();
                String ct = responseContentType(findHeaderIgnoreCase(multiHeaders, "Content-Type").orElse(null),
                        findHeaderIgnoreCase(respHeaders, "Content-Type").orElse(null),
                        httpApi ? HTTP_API_DEFAULT_CONTENT_TYPE : MediaType.APPLICATION_JSON);
                builder.entity(bytes).type(ct);
            }
            return builder.build();
        } catch (Exception e) {
            LOG.warnv("Failed to parse Lambda response: {0}", e.getMessage());
            if (httpApi) {
                // A result an HTTP API cannot parse, and a body said to be base64 that does not
                // decode (measured), are answered as a response it cannot read.
                return httpApiError(500, "Internal Server Error");
            }
            return Response.status(502).entity(result.getPayload()).type(MediaType.APPLICATION_JSON).build();
        }
    }

    /** The status and generic message an HTTP API answers with when its Lambda integration fails. */
    private Response httpApiError(int status, String message) {
        return Response.status(status).entity(jsonMessage(message)).type(MediaType.APPLICATION_JSON).build();
    }

    private static final Pattern WHOLE_STATUS = Pattern.compile("\\d{1,3}");
    private static final Set<String> TRUE_TEXT = Set.of("1", "t", "T", "TRUE", "true", "True");
    private static final Set<String> FALSE_TEXT = Set.of("0", "f", "F", "FALSE", "false", "False");

    /**
     * Whether an HTTP API reads a Lambda proxy response's body as base64, or null when it cannot read
     * isBase64Encoded: its text read as Go's strconv.ParseBool does (measured: "True", "TRUE", "t" and
     * 1 are true, "F" and 0 false, and "tRuE", "yes", 2 and 1.5 unreadable). Left out, it is false.
     */
    private static Boolean httpApiBase64(JsonNode response) {
        JsonNode flag = response.path("isBase64Encoded");
        if (flag.isMissingNode() || flag.isNull()) {
            return false;
        }
        String text = flag.isContainer() ? "" : JsonNodes.asText(flag);
        if (TRUE_TEXT.contains(text)) {
            return true;
        }
        return FALSE_TEXT.contains(text) ? false : null;
    }

    /**
     * The status an HTTP API takes from a Lambda proxy response, or null when it cannot read one: a
     * whole number from 100 to 599, or text that spells one.
     */
    private static Integer httpApiStatusCode(JsonNode response) {
        JsonNode status = response.path("statusCode");
        String text = status.isIntegralNumber() ? JsonNodes.asText(status) : status.isString() ? status.stringValue(null) : "";
        if (!WHOLE_STATUS.matcher(text).matches()) {
            return null;
        }
        int code = Integer.parseInt(text);
        return code >= 100 && code <= 599 ? code : null;
    }

    /**
     * The first of {@code candidates}, given in order of precedence, that is set and holds no control
     * character, or {@code application/json} when none does. A Content-Type holding one is left out
     * of the response by {@code ResponseHeaderFieldFilter}, which would leave the response with no
     * Content-Type at all. The warning names no value, since the one skipped may hold a line break.
     */
    static String responseContentType(String... candidates) {
        for (String candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            if (HttpHeaderFields.isValidValue(candidate)) {
                return candidate;
            }
            LOG.warn("execute-api: passing over a Content-Type that holds a control character");
        }
        return MediaType.APPLICATION_JSON;
    }

    /**
     * HTTP header names are case-insensitive on the wire (RFC 7230 §3.2), and Lambda proxy
     * integrations commonly return lowercased names (e.g. the AWS Lambda Web Adapter emits
     * "content-type", not "Content-Type"). A plain JsonNode#path lookup is exact-case and
     * silently misses those, so Content-Type detection needs to scan case-insensitively.
     * Handles both the "headers" shape (single string value) and the "multiValueHeaders"
     * shape (array value, first element wins).
     */
    private static Optional<String> findHeaderIgnoreCase(JsonNode headersNode, String name) {
        if (headersNode == null || !headersNode.isObject()) {
            return Optional.empty();
        }
        Iterator<Map.Entry<String, JsonNode>> it = headersNode.properties().iterator();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            if (e.getKey().equalsIgnoreCase(name)) {
                JsonNode value = e.getValue().isArray() ? e.getValue().get(0) : e.getValue();
                return value == null || value.isNull() ? Optional.empty() : Optional.of(JsonNodes.asText(value));
            }
        }
        return Optional.empty();
    }

    // ──────────────────────────── AWS (non-proxy) ────────────────────────────

    private MultivaluedMap<String, String> parseFormEncodedBody(String body) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        if (body == null || body.isEmpty()) {
            return params;
        }
        String[] pairs = body.split("&");
        for (String pair : pairs) {
            int idx = pair.indexOf("=");
            if (idx > 0) {
                String key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String value = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                params.add(key, value);
            } else if (idx == -1 && !pair.isEmpty()) {
                String key = URLDecoder.decode(pair, StandardCharsets.UTF_8);
                params.add(key, "");
            }
        }
        return params;
    }

    static Map<String, Object> vtlAuthorizerContext(
            String principalId, Map<String, Object> authorizerContext) {
        Map<String, Object> result = new HashMap<>();
        if (authorizerContext != null) {
            authorizerContext.forEach((key, value) -> {
                if (value != null) {
                    result.put(key, value instanceof Map<?, ?> ? value : value.toString());
                }
            });
        }
        if (principalId != null) {
            result.put("principalId", principalId);
        }
        return result.isEmpty() ? null : result;
    }

    private Response invokeAwsIntegration(GatewayResponseScope scope, String region, String httpMethod, String path,
                                          String stageName, ApiGatewayResource resource,
                                          Integration integration, HttpHeaders headers,
                                          UriInfo uriInfo, byte[] body,
                                          AuthorizerResult authorizerResult,
                                          ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity,
                                          String verifiedCredential) {
        AwsServiceRouter.IntegrationTarget target = serviceRouter.parseIntegrationUri(integration.getUri());
        if (target == null) {
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                    "Cannot parse AWS integration URI: " + integration.getUri());
        }

        String requestId = routeContext.requestId(headers);
        String bodyStr = body != null && body.length > 0 ? new String(body) : null;

        // Build VTL context
        Map<String, String> headerMap = new HashMap<>();
        for (Map.Entry<String, List<String>> e : headers.getRequestHeaders().entrySet()) {
            if (!e.getValue().isEmpty()) headerMap.put(e.getKey(), e.getValue().getFirst());
        }
        Map<String, String> queryMap = new HashMap<>();
        for (Map.Entry<String, List<String>> e : ResteasyRequests.queryParameters(uriInfo).entrySet()) {
            if (!e.getValue().isEmpty()) queryMap.put(e.getKey(), e.getValue().getFirst());
        }
        Map<String, String> pathMap = requestPathParams(resource.getPath(), path);

        String incomingContentType = headerMap.getOrDefault("Content-Type",
                headerMap.getOrDefault("content-type", "application/json"));
        Map<String, Object> vtlAuthorizerContext = vtlAuthorizerContext(
                authorizerResult.principalId(), authorizerResult.context());

        VtlTemplateEngine.VtlContext vtlCtx = new VtlTemplateEngine.VtlContext(
                bodyStr, headerMap, queryMap, pathMap, stageName, httpMethod,
                resource.getPath(), requestId, regionResolver.getAccountId(), scope.stage().getVariables(),
                vtlAuthorizerContext, httpRequestMappingContext(scope, requestId, authorizerResult));

        // AWS selects the request template by the *incoming* request Content-Type. Capture it
        // before parameter mapping runs, since an integration.request.header.Content-Type
        // override (common for SQS query-protocol integrations) would otherwise clobber it and
        // misdirect template selection.

        // Apply request parameter mapping (method.request.* → integration.request.*)
        Map<String, String> integrationReqParams = integration.getRequestParameters();
        if (integrationReqParams != null && !integrationReqParams.isEmpty()) {
            for (Map.Entry<String, String> param : integrationReqParams.entrySet()) {
                String dest = param.getKey();    // integration.request.header.X-Foo or integration.request.querystring.bar
                String source = param.getValue(); // method.request.querystring.q or method.request.header.Auth or method.request.path.id
                List<String> resolvedValues = resolveRequestParameter(source, scope,
                        gatewayRequestPathParams(scope), httpRequestMappingContext(scope, requestId, authorizerResult));
                String resolvedValue = resolvedValues != null ? String.join(",", resolvedValues) : null;
                if (resolvedValue != null) {
                    if (dest.startsWith("integration.request.header.")) {
                        headerMap.put(dest.substring("integration.request.header.".length()), resolvedValue);
                    } else if (dest.startsWith("integration.request.querystring.")) {
                        queryMap.put(dest.substring("integration.request.querystring.".length()), resolvedValue);
                    } else if (dest.startsWith("integration.request.path.")) {
                        pathMap.put(dest.substring("integration.request.path.".length()), resolvedValue);
                    }
                }
            }
        }

        // Content-Type negotiation and passthrough behavior
        RequestTemplateResult requestTemplateResult =
                applyRequestTemplates(scope, integration, incomingContentType, bodyStr, vtlCtx);
        if (requestTemplateResult.rejection() != null) return requestTemplateResult.rejection();
        String transformedBody = requestTemplateResult.body();

        // Dispatch to service.
        //
        // Lambda path-style integrations (arn:aws:apigateway:{region}:lambda:path/...) are
        // handled specially: the function name is extracted from the URI and the rendered
        // request template body is passed directly as the Lambda payload — just like
        // AWS_PROXY, but with request/response VTL mapping applied.
        //
        // For other services: a path-style integration URI (arn:...:{service}:path/...) carries
        // no action: the rendered template body is the AWS query protocol (form-urlencoded,
        // "Action=SendMessage&..."). Action-style URIs (arn:...:{service}:action/{Action})
        // carry the action in the URI and render a JSON body.
        Response serviceResponse;
        int serviceStatus = 500;
        String backendStatusMatchString = null;
        String errorType = null;
        String errorMessage = null;
        String functionErrorMessage = null;
        try {
            if ("lambda".equals(target.service())) {
                String functionName = functionNameFromUri(integration.getUri());
                if (functionName == null || functionName.isBlank()) {
                    throw new AwsException("InvalidParameterValueException",
                            "Cannot resolve Lambda function name from URI: " + integration.getUri(), 400);
                }
                if (!apiGatewayMayInvoke(integration, scope.stage(), functionName, region, scope.apiId(), stageName,
                        httpMethod, path, verifiedCredential)) {
                    return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                            "Internal server error");
                }
                byte[] payload = transformedBody != null ? transformedBody.getBytes(StandardCharsets.UTF_8) : new byte[0];
                InvokeResult invokeResult = lambdaService.invokeTarget(region, functionName, payload, InvocationType.RequestResponse);
                String lambdaResponseBody = invokeResult.getPayload() != null
                        ? new String(invokeResult.getPayload(), StandardCharsets.UTF_8) : "{}";
                int lambdaStatus = invokeResult.getStatusCode() > 0 ? invokeResult.getStatusCode() : 200;
                if (invokeResult.getFunctionError() != null) {
                    errorType = invokeResult.getFunctionError();
                    errorMessage = lambdaResponseBody;
                    functionErrorMessage = LambdaFunctionErrors.errorMessage(objectMapper.reader(), lambdaResponseBody);
                }
                serviceResponse = Response.status(lambdaStatus)
                        .entity(lambdaResponseBody)
                        .type(MediaType.APPLICATION_JSON).build();
            } else {
                boolean query = target.action() == null;
                MultivaluedMap<String, String> formParams = null;
                JsonNode requestJson;
                if (query) {
                    formParams = AwsServiceRouter.parseFormUrlEncoded(transformedBody);
                    if ("sqs".equals(target.service()) && target.path() != null) {
                        formParams.computeIfAbsent("QueueUrl", (_) -> {
                            String resourcePath = target.path();
                            int indexOfLastSlash = resourcePath.lastIndexOf('/');
                            String queueName = indexOfLastSlash >= 0 && indexOfLastSlash < resourcePath.length() - 1
                                    ? resourcePath.substring(indexOfLastSlash + 1) : resourcePath;

                            return Collections.singletonList(queueName);
                        });
                    }
                    requestJson = null;
                } else {
                    requestJson = objectMapper.readTree(transformedBody);
                }
                Optional<ApiGatewayIntegrationAuthorizer.ServiceCallRefusal> refusal = serviceCallRefusal(scope,
                        integration, target.service(), query ? formParams.getFirst("Action") : target.action(),
                        query ? SentRequest.form(formParams) : SentRequest.json(requestJson), region, stageName,
                        httpMethod, path, verifiedCredential);
                if (refusal.isPresent() && refusal.get().roleNotAssumable()) {
                    return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500,
                            "Internal server error");
                }
                if (refusal.isPresent()) {
                    serviceResponse = IamEnforcementFilter.accessDeniedAnswer(target.service(),
                            query ? WireProtocol.AWS_QUERY : WireProtocol.AWS_JSON_1_1, refusal.get().reason());
                } else if (query) {
                    serviceResponse = serviceRouter.invokeQuery(target.service(), formParams, region);
                } else {
                    IntegrationCaller caller = IntegrationCaller.of(StageVariables.substitute(
                            integration.getCredentials(), scope.stage().getVariables()), verifiedCredential);
                    serviceResponse = serviceRouter.invoke(target.service(), target.action(), requestJson, region,
                            caller);
                }
            }
        } catch (AwsException e) {
            serviceStatus = e.getHttpStatus();
            backendStatusMatchString = Integer.toString(serviceStatus);
            errorType = e.getErrorCode();
            errorMessage = e.getMessage();
            serviceResponse = null;
        } catch (Exception e) {
            errorType = "InternalError";
            errorMessage = e.getMessage() != null ? e.getMessage() : "Service invocation failed";
            serviceResponse = null;
        }

        // Build response body string
        String responseBodyStr;
        if (serviceResponse != null) {
            serviceStatus = serviceResponse.getStatus();
            backendStatusMatchString = Integer.toString(serviceStatus);
            Object entity = serviceResponse.getEntity();
            if (entity instanceof String text) {
                responseBodyStr = text;
            } else if (entity != null) {
                // A JSON node or an error record is written as the service writes it on the wire.
                try {
                    responseBodyStr = objectMapper.writeValueAsString(entity);
                } catch (Exception e) {
                    LOG.debugv(e, "Could not write the {0} answer as JSON", target.service());
                    responseBodyStr = entity.toString();
                }
            } else {
                responseBodyStr = "{}";
            }

            // Check if service returned an error status
            if (serviceStatus >= 400) {
                try {
                    JsonNode errorNode = objectMapper.readTree(responseBodyStr);
                    errorType = JsonNodes.asText(errorNode.path("__type"), JsonNodes.asText(errorNode.path("errorType"), null));
                    errorMessage = JsonNodes.asText(errorNode.path("message"), JsonNodes.asText(errorNode.path("Message"), JsonNodes.asText(errorNode.path("errorMessage"), "Service error")));
                } catch (Exception ignored) {
                    errorType = "ServiceError";
                    errorMessage = responseBodyStr;
                }
            }
        } else {
            responseBodyStr = String.format("{\"errorMessage\":\"%s\",\"errorType\":\"%s\"}",
                    errorMessage != null ? errorMessage.replace("\"", "\\\"") : "Unknown error",
                    errorType != null ? errorType : "UnknownError");
        }

        String errorMatchString = errorType != null
                ? errorType + (errorMessage != null ? ": " + errorMessage : "")
                : errorMessage;
        // API Gateway tests a Lambda error against selectionPattern by the payload's errorMessage alone.
        // A payload without a textual errorMessage keeps the error type and whole payload as the subject.
        String selectionMatchString = "lambda".equals(target.service())
                ? (functionErrorMessage != null ? functionErrorMessage : errorMatchString)
                : backendStatusMatchString;

        // Case-insensitive: an integration.response.header.X-Foo mapping must resolve regardless of
        // the casing the backend or client library used for the header name.
        Map<String, String> serviceResponseHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (serviceResponse != null) {
            for (Map.Entry<String, List<String>> e : serviceResponse.getStringHeaders().entrySet()) {
                if (!e.getValue().isEmpty()) serviceResponseHeaders.put(e.getKey(), e.getValue().get(0));
            }
        }

        VtlTemplateEngine.VtlContext responseMappingCtx = new VtlTemplateEngine.VtlContext(
                responseBodyStr, headerMap, queryMap, pathMap, stageName, httpMethod,
                resource.getPath(), requestId, regionResolver.getAccountId(), scope.stage().getVariables(),
                vtlAuthorizerContext, httpRequestMappingContext(scope, requestId, authorizerResult));

        int fallbackStatus = errorType != null ? 500 : (serviceStatus >= 400 ? serviceStatus : 200);
        return mapIntegrationResponse(integration, selectionMatchString, responseBodyStr, fallbackStatus,
                serviceResponseHeaders, responseMappingCtx, MediaType.APPLICATION_JSON);
    }

    /**
     * Outcome of request-template negotiation: either a rendered request body plus the media type
     * it was rendered as, or a ready-made rejection when {@code passthroughBehavior} forbids
     * passing the payload through untransformed.
     */
    private record RequestTemplateResult(String body, String contentType, Response rejection) {}

    /**
     * Selects a request template by the incoming {@code Content-Type} and renders it, applying
     * {@code passthroughBehavior} when no template matches. Shared by the {@code AWS} and
     * {@code HTTP} (non-proxy) integration types, which negotiate identically.
     */
    private RequestTemplateResult applyRequestTemplates(GatewayResponseScope scope, Integration integration,
                                                        String incomingContentType, String bodyStr,
                                                        VtlTemplateEngine.VtlContext vtlCtx) {
        Response unsupportedMediaType = gatewayResponse(scope, GatewayResponseType.UNSUPPORTED_MEDIA_TYPE, 415,
                "Unsupported Media Type");
        Map<String, String> requestTemplates = integration.getRequestTemplates();

        RequestTemplateResult requestTemplateResult = new RequestTemplateResult(bodyStr != null ? bodyStr : "", incomingContentType, null);
        if (requestTemplates == null || requestTemplates.isEmpty()) {
            // No templates defined at all
            if ("NEVER".equalsIgnoreCase(integration.getPassthroughBehavior())) {
                return new RequestTemplateResult(null, null, unsupportedMediaType);
            }
            return requestTemplateResult;
        }

        // Try exact match first, then without charset: "application/json; charset=utf-8" → "application/json"
        String matchedType = incomingContentType;
        String template = requestTemplates.get(incomingContentType);
        if (template == null) {
            String baseType = incomingContentType.contains(";")
                    ? incomingContentType.substring(0, incomingContentType.indexOf(';')).trim()
                    : incomingContentType;
            template = requestTemplates.get(baseType);
            if (template != null) matchedType = baseType;
        }

        if (template != null) {
            // The template's own key is the media type the backend should be told it is receiving.
            return new RequestTemplateResult(vtlEngine.evaluate(template, vtlCtx).body(), matchedType, null);
        }

        // No matching template for this Content-Type. NEVER forbids passthrough outright;
        // WHEN_NO_TEMPLATES rejects because templates exist but none matched.
        String behavior = integration.getPassthroughBehavior();
        if ("NEVER".equalsIgnoreCase(behavior) || "WHEN_NO_TEMPLATES".equalsIgnoreCase(behavior)) {
            return new RequestTemplateResult(null, null, unsupportedMediaType);
        }
        // WHEN_NO_MATCH (default) — passthrough
        return requestTemplateResult;
    }

    /**
     * Maps an integration result onto the method response: selects the matching
     * {@link IntegrationResponse}, renders its response template, then applies
     * {@code $context.responseOverride} assignments and {@code responseParameters} header mappings.
     *
     * @param selectionMatchString what {@code selectionPattern} regexes are tested against — the
     *                             error text for Lambda integrations, the backend's HTTP status
     *                             code for other {@code AWS} and {@code HTTP} integrations
     * @param fallbackStatus       status used when no integration response is configured or matched
     */
    private Response mapIntegrationResponse(Integration integration, String selectionMatchString,
                                            String responseBodyStr, int fallbackStatus,
                                            Map<String, String> integrationResponseHeaders,
                                            VtlTemplateEngine.VtlContext responseMappingCtx,
                                            String defaultContentType) {
        return mapIntegrationResponse(integration, selectionMatchString, responseBodyStr, null,
                fallbackStatus, integrationResponseHeaders, responseMappingCtx, defaultContentType);
    }

    private Response mapIntegrationResponse(Integration integration, String selectionMatchString,
                                            String responseBodyStr, byte[] rawResponseBody,
                                            int fallbackStatus,
                                            Map<String, String> integrationResponseHeaders,
                                            VtlTemplateEngine.VtlContext responseMappingCtx,
                                            String defaultContentType) {
        Map<String, IntegrationResponse> integrationResponses = integration.getIntegrationResponses();
        IntegrationResponse matchedResponse = null;
        IntegrationResponse defaultResponse = null;

        if (integrationResponses != null && !integrationResponses.isEmpty()) {
            for (IntegrationResponse ir : integrationResponses.values()) {
                if (ir.selectionPattern() == null || ir.selectionPattern().isEmpty()) {
                    defaultResponse = ir;
                } else if (selectionMatchString != null) {
                    try {
                        if (Pattern.matches(ir.selectionPattern(), selectionMatchString)) {
                            matchedResponse = ir;
                            break;
                        }
                    } catch (Exception ignored) {
                        // Invalid regex — skip
                    }
                }
            }
            if (matchedResponse == null) {
                matchedResponse = defaultResponse;
            }
        }

        // Determine final status code and body
        int finalStatus;
        String finalBody;
        VtlTemplateEngine.EvaluateResult templateResult = null;

        if (matchedResponse != null) {
            finalStatus = Integer.parseInt(matchedResponse.statusCode());

            Map<String, String> responseTemplates = matchedResponse.responseTemplates();
            if (responseTemplates != null && !responseTemplates.isEmpty()) {
                String responseTemplate = responseTemplates.getOrDefault("application/json",
                        responseTemplates.values().iterator().next());
                if (responseTemplate != null && !responseTemplate.isEmpty()) {
                    templateResult = vtlEngine.evaluate(responseTemplate, responseMappingCtx);
                    finalBody = templateResult.body();
                } else {
                    finalBody = responseBodyStr;
                }
            } else {
                finalBody = responseBodyStr;
            }
        } else {
            finalStatus = fallbackStatus;
            finalBody = responseBodyStr;
        }

        // Apply $context.responseOverride assignments from the response template (if any).
        if (templateResult != null && templateResult.statusOverride() != null) {
            finalStatus = templateResult.statusOverride();
        }

        // Integration-response contentHandling is an output conversion, applied after templates:
        // CONVERT_TO_TEXT base64-encodes a binary payload for the caller, CONVERT_TO_BINARY decodes
        // a base64 text payload back to bytes.
        Object entity = finalBody;
        String responseContentHandling = matchedResponse != null ? matchedResponse.contentHandling() : null;
        if ("CONVERT_TO_TEXT".equalsIgnoreCase(responseContentHandling)) {
            byte[] source = templateResult == null && rawResponseBody != null
                    ? rawResponseBody : finalBody.getBytes(StandardCharsets.UTF_8);
            entity = Base64.getEncoder().encodeToString(source);
        } else if ("CONVERT_TO_BINARY".equalsIgnoreCase(responseContentHandling)) {
            try {
                entity = Base64.getDecoder().decode(finalBody.trim());
            } catch (IllegalArgumentException e) {
                LOG.debugv("CONVERT_TO_BINARY: response body is not valid base64, returning it unchanged");
            }
        }

        Response.ResponseBuilder rb = Response.status(finalStatus)
                .entity(entity);

        String contentType = null;

        // Apply $context.responseOverride header assignments.
        if (templateResult != null && !templateResult.headerOverrides().isEmpty()) {
            for (Map.Entry<String, String> hdr : templateResult.headerOverrides().entrySet()) {
                if ("Content-Type".equalsIgnoreCase(hdr.getKey())) {
                    contentType = hdr.getValue();
                } else {
                    rb.header(hdr.getKey(), hdr.getValue());
                }
            }
        }

        // Apply response parameter mapping (header mapping from responseParameters config).
        if (matchedResponse != null && matchedResponse.responseParameters() != null) {
            for (Map.Entry<String, String> param : matchedResponse.responseParameters().entrySet()) {
                String dest = param.getKey();   // method.response.header.X-Foo
                String source = param.getValue(); // integration.response.header.X-Bar or 'static' or integration.response.body.jsonpath
                if (!dest.startsWith("method.response.header.")) continue;
                String headerName = dest.substring("method.response.header.".length());
                String headerValue = resolveResponseParameter(source, integrationResponseHeaders, responseBodyStr);
                if (headerValue != null) {
                    if ("Content-Type".equalsIgnoreCase(headerName)) {
                        contentType = headerValue;
                    } else {
                        rb.header(headerName, headerValue);
                    }
                }
            }
        }

        rb.type(responseContentType(contentType, defaultContentType));
        return rb.build();
    }

    private String resolveResponseParameter(String source, Map<String, String> serviceHeaders, String responseBody) {
        if (source == null) return null;
        // Static value: 'some value'
        if (source.startsWith("'") && source.endsWith("'")) {
            return source.substring(1, source.length() - 1);
        }
        // Integration response header
        if (source.startsWith("integration.response.header.")) {
            String headerName = source.substring("integration.response.header.".length());
            return serviceHeaders.get(headerName);
        }
        // Integration response body (JSONPath)
        if (source.startsWith("integration.response.body.")) {
            String jsonPath = "$." + source.substring("integration.response.body.".length());
            try {
                JsonNode root = objectMapper.readTree(responseBody);
                JsonNode node = VtlTemplateEngine.InputVariable.resolvePath(root, jsonPath,
                        jsonPathConfiguration);
                return bodyValueText(node);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private Map<String, Object> httpRequestMappingContext(GatewayResponseScope scope, String requestId,
                                                         AuthorizerResult authorizerResult) {
        Map<String, Object> context = restRequestContext(scope, requestId);
        context.put("authorizer", vtlAuthorizerContext(authorizerResult.principalId(), authorizerResult.context()));
        return context;
    }

    private Map<String, Object> restRequestContext(GatewayResponseScope scope, String requestId) {
        String region = scope.region() != null ? scope.region() : regionResolver.getDefaultRegion();
        GatewayContextValues values = gatewayContextValues(scope.apiId(), region, scope.headers());
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("accountId", values.accountId());
        context.put("apiId", scope.apiId());
        context.put("deploymentId", scope.stage() != null ? scope.stage().getDeploymentId() : null);
        context.put("domainName", values.domainName());
        context.put("domainPrefix", values.domainPrefix());
        context.put("extendedRequestId", values.extendedRequestId());
        context.put("httpMethod", scope.httpMethod());
        context.put("path", "/" + scope.stageName() + scope.path());
        context.put("protocol", "HTTP/1.1");
        context.put("requestId", requestId);
        context.put("requestTime", values.requestTime());
        context.put("requestTimeEpoch", values.requestTimeEpoch());
        context.put("resourceId", scope.resource() != null ? scope.resource().getId() : "");
        context.put("resourcePath", scope.resource() != null ? scope.resource().getPath() : "");
        context.put("stage", scope.stageName());
        context.put("identity", restRequestIdentity(scope));
        return context;
    }

    /**
     * The {@code $context} values REST and HTTP APIs build the same way: the account, the domain the caller
     * addressed, the gateway-generated request id and the request time. An HTTP API reports its request id as
     * {@code extendedRequestId} instead.
     */
    private record GatewayContextValues(String accountId, String domainName, String domainPrefix,
                                        String extendedRequestId, String requestTime, long requestTimeEpoch) {}

    private GatewayContextValues gatewayContextValues(String apiId, String region, HttpHeaders headers) {
        Instant requestTime = routeContext.requestTime();
        String domain = restDomainName(apiId, region, headers);
        return new GatewayContextValues(regionResolver.getAccountId(), domain, domain.split("\\.")[0],
                routeContext.extendedRequestId(), GATEWAY_REQUEST_TIME.format(requestTime.atZone(ZoneOffset.UTC)),
                requestTime.toEpochMilli());
    }

    private String restDomainName(String apiId, String region, HttpHeaders headers) {
        String host = headers != null ? headers.getHeaderString("Host") : null;
        if (host != null) {
            try {
                String domain = URI.create("http://" + host).getHost();
                if (domain != null) {
                    return domain;
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid client hosts must not break integration events or intended gateway errors.
            }
        }
        return AwsEndpoints.executeApiHost(apiId, region);
    }

    private Map<String, Object> restRequestIdentity(GatewayResponseScope scope) {
        ExecuteApiSigV4Authorizer.CallerIdentity caller = scope.iamIdentity();
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("sourceIp", routeContext.sourceIp());
        identity.put("userAgent", scope.headers() != null ? scope.headers().getHeaderString("User-Agent") : null);
        identity.put("apiKey", scope.apiKey() != null ? scope.apiKey().value() : null);
        identity.put("apiKeyId", scope.apiKey() != null ? scope.apiKey().id() : null);
        identity.put("accessKey", caller != null ? caller.accessKey() : null);
        identity.put("accountId", caller != null ? caller.accountId() : null);
        identity.put("caller", caller != null ? caller.userId() : null);
        identity.put("user", caller != null ? caller.userId() : null);
        identity.put("userArn", caller != null ? caller.userArn() : null);
        return identity;
    }

    private record HttpRequestParameters(Map<String, List<String>> headers, Map<String, List<String>> query,
                                         Map<String, String> path, Map<String, String> rawPath) { }

    private HttpRequestParameters mapHttpRequestParameters(GatewayResponseScope scope, Integration integration,
                                                            Map<String, Object> context, Map<String, String> path,
                                                            Map<String, String> rawPath,
                                                            Map<String, List<String>> headers,
                                                            Map<String, List<String>> query) {
        Map<String, List<String>> outHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        outHeaders.putAll(headers);
        Map<String, List<String>> outQuery = new LinkedHashMap<>(query);
        Map<String, String> outPath = new LinkedHashMap<>(path);
        Map<String, String> outRawPath = new LinkedHashMap<>(rawPath);
        if (integration.getRequestParameters() == null) {
            return new HttpRequestParameters(outHeaders, outQuery, outPath, outRawPath);
        }
        for (Map.Entry<String, String> mapping : integration.getRequestParameters().entrySet()) {
            String destination = mapping.getKey();
            String source = mapping.getValue();
            List<String> values = resolveRequestParameter(source, scope, path, context);
            if (destination.startsWith("integration.request.header.")) {
                String name = destination.substring("integration.request.header.".length());
                // An absent trusted context mapping must never retain a client-provided value.
                if (source != null && source.startsWith("context.")) {
                    outHeaders.remove(name);
                }
                if (values != null) {
                    outHeaders.put(name, values);
                }
            } else if (values != null && destination.startsWith("integration.request.querystring.")) {
                outQuery.put(destination.substring("integration.request.querystring.".length()), values);
            } else if (values != null && destination.startsWith("integration.request.path.")) {
                String name = destination.substring("integration.request.path.".length());
                outPath.put(name, String.join(",", values));
                // Only a value copied from the request path has a caller's encoding to keep.
                String rawValue = source.startsWith("method.request.path.")
                        ? rawPath.get(source.substring("method.request.path.".length())) : null;
                if (rawValue != null) {
                    outRawPath.put(name, rawValue);
                } else {
                    outRawPath.remove(name);
                }
            }
        }
        return new HttpRequestParameters(outHeaders, outQuery, outPath, outRawPath);
    }

    private static Map<String, String> joinedParameterValues(Map<String, List<String>> parameters) {
        Map<String, String> single = new LinkedHashMap<>();
        parameters.forEach((name, values) -> single.put(name, String.join(",", values)));
        return single;
    }

    private List<String> resolveRequestParameter(String source, GatewayResponseScope scope,
                                                 Map<String, String> path, Map<String, Object> context) {
        if (source == null) {
            return null;
        }
        if (source.startsWith("method.request.multivalueheader.")) {
            return nonemptyValues(scope.headers().getRequestHeader(source.substring("method.request.multivalueheader.".length())));
        }
        if (source.startsWith("method.request.multivaluequerystring.")) {
            return nonemptyValues(ResteasyRequests.queryParameters(scope.uriInfo()).get(source.substring("method.request.multivaluequerystring.".length())));
        }
        String value = resolveScalarRequestParameter(source, scope, path, context);
        return value != null ? List.of(value) : null;
    }

    private static List<String> nonemptyValues(List<String> values) {
        return values != null && !values.isEmpty() ? List.copyOf(values) : null;
    }

    private String resolveScalarRequestParameter(String source, GatewayResponseScope scope,
                                                  Map<String, String> path, Map<String, Object> context) {
        if (source.startsWith("method.request.querystring.")) {
            return ResteasyRequests.queryParameters(scope.uriInfo()).getFirst(source.substring("method.request.querystring.".length()));
        }
        if (source.startsWith("method.request.path.")) {
            return path.get(source.substring("method.request.path.".length()));
        }
        if (source.startsWith("method.request.header.")) {
            List<String> values = scope.headers().getRequestHeader(source.substring("method.request.header.".length()));
            return values != null && !values.isEmpty() ? values.getFirst() : null;
        }
        if (source.startsWith("context.")) {
            Object value = contextValue(context, source.substring("context.".length()));
            return value instanceof String || value instanceof Number || value instanceof Boolean ? value.toString() : null;
        }
        if (source.startsWith("stageVariables.")) {
            return scope.stage().getVariables().get(source.substring("stageVariables.".length()));
        }
        if (source.startsWith("method.request.body")) {
            return resolveRequestBodyParameter(source, scope.body());
        }
        if (source.length() >= 2 && source.startsWith("'") && source.endsWith("'")) {
            return source.substring(1, source.length() - 1);
        }
        return null;
    }

    private String resolveRequestBodyParameter(String source, byte[] body) {
        if (body == null) {
            return null;
        }
        if (source.equals("method.request.body")) {
            return new String(body, StandardCharsets.UTF_8);
        }
        if (!source.startsWith("method.request.body.") && !source.startsWith("method.request.body[")) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root == null) {
                return null;
            }
            String path = "$" + source.substring("method.request.body".length());
            Object resolved = JsonPath.using(jsonPathConfiguration).parse(root).read(path);
            JsonNode value = resolved instanceof JsonNode node ? node : objectMapper.valueToTree(resolved);
            return bodyValueText(value);
        } catch (JacksonException | InvalidPathException exception) {
            LOG.debugv("Request body parameter {0} could not be resolved: {1}", source, exception.getMessage());
            return null;
        }
    }

    /** A value selected from a body as parameter text: null when missing or null, a container as its JSON. */
    private static String bodyValueText(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        return value.isContainer() ? value.toString() : JsonNodes.asText(value);
    }

    // ──────────────────────────── MOCK ────────────────────────────

    private Response invokeMock(GatewayResponseScope scope, String region, String httpMethod, String path,
                                String stageName, ApiGatewayResource resource, Integration integration,
                                HttpHeaders headers, UriInfo uriInfo, byte[] body,
                                AuthorizerResult authorizerResult) {
        String requestId = routeContext.requestId(headers);
        String bodyStr = body != null && body.length > 0 ? new String(body) : null;

        Map<String, String> headerMap = new HashMap<>();
        for (Map.Entry<String, List<String>> e : headers.getRequestHeaders().entrySet()) {
            if (!e.getValue().isEmpty()) {
                headerMap.put(e.getKey(), e.getValue().get(0));
            }
        }
        Map<String, String> queryMap = new HashMap<>();
        for (Map.Entry<String, List<String>> e : ResteasyRequests.queryParameters(uriInfo).entrySet()) {
            if (!e.getValue().isEmpty()) {
                queryMap.put(e.getKey(), e.getValue().get(0));
            }
        }
        Map<String, String> pathMap = requestPathParams(resource.getPath(), path);

        VtlTemplateEngine.VtlContext vtlCtx = new VtlTemplateEngine.VtlContext(
                bodyStr, headerMap, queryMap, pathMap, stageName, httpMethod,
                resource.getPath(), requestId, regionResolver.getAccountId(), scope.stage().getVariables(),
                vtlAuthorizerContext(authorizerResult.principalId(), authorizerResult.context()),
                httpRequestMappingContext(scope, requestId, authorizerResult));

        // A MOCK has no backend: the request template *is* the integration response, and the
        // "statusCode" it renders is what the integration responses' selectionPatterns are
        // matched against. Previously only the integration response keyed "200" was ever
        // consulted, so a preflight declared with any other status (CDK's addCorsPreflight
        // emits a single "204" response) came back as a bare 200 with no CORS headers.
        Map<String, IntegrationResponse> integrationResponses = integration.getIntegrationResponses();
        if (integrationResponses == null || integrationResponses.isEmpty()) {
            // Leniency: AWS fails with a 500 configuration error when no output mapping exists;
            // Floci keeps answering an empty 200 so a bare MOCK stays usable as a stub. Checked
            // before rendering the request template so a malformed template cannot break the stub.
            return Response.ok().build();
        }
        Integer mockStatus = resolveMockStatusCode(integration, resource, httpMethod, headers, bodyStr, vtlCtx);
        if (mockStatus == null) {
            // A request template that does not render is a configuration error on AWS too.
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500, "Internal server error");
        }
        IntegrationResponse ir = selectMockIntegrationResponse(integrationResponses, mockStatus);
        if (ir == null) {
            LOG.warnv("execute-api: MOCK {0} {1} produced statusCode {2} but no integration response "
                    + "matches it and none is the default", httpMethod, resource.getPath(), mockStatus);
            return gatewayResponse(scope, GatewayResponseType.API_CONFIGURATION_ERROR, 500, "Internal server error");
        }

        String template = ir.responseTemplates() != null
                ? ir.responseTemplates().getOrDefault("application/json", "") : "";

        int status = Integer.parseInt(ir.statusCode());
        String responseBody = null;
        Map<String, String> vtlHeaderOverrides = new HashMap<>();

        if (!template.isEmpty()) {
            // Evaluate the response template through VTL (supports $context.responseOverride etc.)
            VtlTemplateEngine.EvaluateResult result = vtlEngine.evaluate(template, vtlCtx);
            if (result.statusOverride() != null) {
                status = result.statusOverride();
            }
            responseBody = result.body();
            vtlHeaderOverrides = result.headerOverrides();
        }

        Response.ResponseBuilder rb = Response.status(status).type(MediaType.APPLICATION_JSON);
        if (responseBody != null) {
            rb.entity(responseBody);
        }

        // $context.responseOverride header assignments (VTL) take precedence.
        for (Map.Entry<String, String> hdr : vtlHeaderOverrides.entrySet()) {
            rb.header(hdr.getKey(), hdr.getValue());
        }
        // Header names a VTL $context.responseOverride already set (HTTP header names are
        // case-insensitive); these win, so skip a responseParameters entry for the same header
        // rather than adding a second value for it.
        Set<String> vtlOverriddenHeaders = new HashSet<>();
        for (String name : vtlHeaderOverrides.keySet()) {
            vtlOverriddenHeaders.add(name.toLowerCase(Locale.ROOT));
        }

        // Apply static header mappings from the integration response's responseParameters.
        // This is what makes MOCK-integration CORS work (e.g. OPTIONS preflight returning
        // Access-Control-Allow-Origin/-Methods/-Headers). A MOCK has no backend, so only
        // static ('literal') and response-body-JSONPath sources resolve; header sources
        // (integration.response.header.*) yield null and are skipped.
        if (ir.responseParameters() != null) {
            for (Map.Entry<String, String> param : ir.responseParameters().entrySet()) {
                String dest = param.getKey();   // method.response.header.X-Foo
                if (!dest.startsWith("method.response.header.")) {
                    continue;
                }
                String headerName = dest.substring("method.response.header.".length());
                if (vtlOverriddenHeaders.contains(headerName.toLowerCase(Locale.ROOT))) {
                    continue;   // a VTL $context.responseOverride for this header takes precedence
                }
                String headerValue = resolveResponseParameter(param.getValue(),
                        new HashMap<>(), responseBody != null ? responseBody : "{}");
                if (headerValue != null) {
                    rb.header(headerName, headerValue);
                }
            }
        }

        return rb.build();
    }

    /**
     * Matches the {@code statusCode} a MOCK request template renders, e.g. {@code {"statusCode": 200}}.
     * The key is accepted unquoted because API Gateway tolerates the {@code { statusCode: 200 }}
     * shorthand that CDK's {@code addCorsPreflight} emits.
     */
    private static final Pattern MOCK_STATUS_CODE = Pattern.compile(
            "[\"']?statusCode[\"']?\\s*:\\s*[\"']?(\\d{3})[\"']?");

    /**
     * Resolves the status code a MOCK integration "returns" by rendering its request template
     * (chosen by the request's Content-Type, falling back to {@code application/json} and then
     * to the only template configured) and reading the {@code statusCode} the <em>rendered</em>
     * output declares, so VTL conditionals decide exactly as they do on AWS. Without a template
     * the passthrough request body is inspected instead. Defaults to 200 when nothing declares
     * one, and returns {@code null} when the template fails to render: that is a configuration
     * error the caller must surface, not a successful mock.
     */
    private Integer resolveMockStatusCode(Integration integration, ApiGatewayResource resource, String httpMethod,
                                          HttpHeaders headers, String bodyStr,
                                          VtlTemplateEngine.VtlContext vtlCtx) {
        String template = selectRequestTemplate(integration.getRequestTemplates(), headers);
        String source;
        if (template != null && !template.isEmpty()) {
            try {
                source = vtlEngine.evaluate(template, vtlCtx).body();
            } catch (RuntimeException e) {
                // Log identifiers only: the template body is API-owner content and may embed secrets.
                LOG.warnv("execute-api: MOCK request template for {0} {1} failed to render: {2}",
                        httpMethod, resource.getPath(), e.getMessage());
                return null;
            }
        } else {
            source = bodyStr;
        }
        Integer status = parseMockStatusCode(source);
        return status != null ? status : 200;
    }

    private static String selectRequestTemplate(Map<String, String> templates, HttpHeaders headers) {
        if (templates == null || templates.isEmpty()) {
            return null;
        }
        String contentType = headers != null ? headers.getHeaderString("Content-Type") : null;
        if (contentType != null) {
            String mediaType = contentType.split(";", 2)[0].trim();
            for (Map.Entry<String, String> e : templates.entrySet()) {
                if (e.getKey().equalsIgnoreCase(mediaType)) {
                    return e.getValue();
                }
            }
        }
        String json = templates.get("application/json");
        if (json != null) {
            return json;
        }
        return templates.size() == 1 ? templates.values().iterator().next() : null;
    }

    private static Integer parseMockStatusCode(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        Matcher m = MOCK_STATUS_CODE.matcher(text);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    /**
     * Picks the integration response for a MOCK status code the way API Gateway does: the first
     * response whose {@code selectionPattern} matches the status code wins, otherwise the response
     * without a pattern (the default) is used. Returns {@code null} when neither exists.
     */
    private static IntegrationResponse selectMockIntegrationResponse(
            Map<String, IntegrationResponse> integrationResponses, int mockStatus) {
        String statusText = String.valueOf(mockStatus);
        IntegrationResponse defaultResponse = null;
        for (IntegrationResponse ir : integrationResponses.values()) {
            if (ir.selectionPattern() == null || ir.selectionPattern().isEmpty()) {
                if (defaultResponse == null) {
                    defaultResponse = ir;
                }
                continue;
            }
            try {
                if (Pattern.matches(ir.selectionPattern(), statusText)) {
                    return ir;
                }
            } catch (PatternSyntaxException e) {
                // A malformed selectionPattern cannot match anything; keep evaluating the others
                // so a valid pattern or the default response still answers.
                LOG.warnv("execute-api: ignoring invalid selectionPattern {0} on integration response {1}: {2}",
                        ir.selectionPattern(), ir.statusCode(), e.getDescription());
            }
        }
        return defaultResponse;
    }

    // ──────────────────────────── API Gateway v2 dispatch ────────────────────────────

    /**
     * The headers an HTTP API's CORS configuration sets, which API Gateway ignores when an
     * integration returns them, lowercased for a case-insensitive match.
     */
    private static final Set<String> HTTP_API_CORS_HEADERS = Set.of(
            "access-control-allow-origin",
            "access-control-allow-credentials",
            "access-control-expose-headers",
            "access-control-max-age",
            "access-control-allow-methods",
            "access-control-allow-headers");

    /**
     * Applies an HTTP API's CORS configuration to the response of one of its requests, as measured
     * on AWS (eu-west-1, 2026-10-16 and 2026-10-18). Once the API has a configuration, AWS drops
     * the CORS headers an integration returns and sets its own on whatever answers: the
     * integration, or API Gateway itself refusing the request (an authorizer's 401 or 403, an
     * unsigned AWS_IAM call's 403) or failing it (a function that is gone, throttled or not
     * invocable). A request whose {@code Origin} is allowed gets
     * {@code Access-Control-Allow-Origin}, and {@code Access-Control-Allow-Credentials} and
     * {@code Access-Control-Expose-Headers} when configured, whatever its method. An OPTIONS
     * request is a preflight instead: it gets the origin, credentials,
     * {@code Access-Control-Allow-Methods}, {@code Access-Control-Allow-Headers} and
     * {@code Access-Control-Max-Age}, and only when the method and every header it asks for are
     * allowed; otherwise, or without {@code Access-Control-Request-Method}, no CORS header at all.
     * A preflight that gets them always carries {@code Access-Control-Allow-Headers}, empty when
     * none are configured. Lists are joined with a bare comma, and AWS adds no {@code Vary} except
     * to a preflight (see {@link #preflightVariesByOrigin}).
     */
    private static Response withHttpApiCors(Api.Cors cors, String httpMethod, HttpHeaders headers,
                                            Response response) {
        return headers == null
                ? withHttpApiCors(cors, httpMethod, null, null, null, response)
                : withHttpApiCors(cors, httpMethod, headers.getHeaderString("Origin"),
                        headers.getHeaderString("Access-Control-Request-Method"),
                        headers.getHeaderString("Access-Control-Request-Headers"), response);
    }

    static Response withHttpApiCors(Api.Cors cors, String httpMethod, String origin, String requestedMethod,
                                    String requestedHeaders, Response response) {
        if (cors == null) {
            return response;
        }
        Response.ResponseBuilder builder = Response.status(response.getStatus()).entity(response.getEntity());
        for (Map.Entry<String, List<Object>> header : response.getHeaders().entrySet()) {
            if (HTTP_API_CORS_HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                continue;
            }
            for (Object value : header.getValue()) {
                builder.header(header.getKey(), value);
            }
        }
        String allowOrigin = matchingCorsOrigin(cors.allowOrigins(), origin);
        if (allowOrigin == null) {
            return builder.build();
        }
        if ("OPTIONS".equalsIgnoreCase(httpMethod)) {
            if (requestedMethod == null || !corsAllows(cors.allowMethods(), requestedMethod)
                    || !corsAllowsEvery(cors.allowHeaders(), requestedHeaders)) {
                return builder.build();
            }
            builder.header("Access-Control-Allow-Origin", allowOrigin);
            putCorsListHeader(builder, "Access-Control-Allow-Methods", cors.allowMethods());
            builder.header("Access-Control-Allow-Headers", corsList(cors.allowHeaders()));
            if (Boolean.TRUE.equals(cors.allowCredentials())) {
                builder.header("Access-Control-Allow-Credentials", "true");
            }
            if (cors.maxAge() != null) {
                builder.header("Access-Control-Max-Age", cors.maxAge());
            }
            if (preflightVariesByOrigin(cors.allowOrigins())) {
                builder.header("Vary", "origin");
            }
            return builder.build();
        }
        builder.header("Access-Control-Allow-Origin", allowOrigin);
        if (Boolean.TRUE.equals(cors.allowCredentials())) {
            builder.header("Access-Control-Allow-Credentials", "true");
        }
        putCorsListHeader(builder, "Access-Control-Expose-Headers", cors.exposeHeaders());
        return builder.build();
    }

    /**
     * Whether a preflight's answer depends on its {@code Origin}, which AWS marks with
     * {@code Vary: origin}: unless the configuration names a single exact origin or {@code *}, even
     * when the answer is {@code *} (measured, eu-west-1, 2026-10-18).
     */
    private static boolean preflightVariesByOrigin(List<String> allowOrigins) {
        String first = allowOrigins.get(0);
        return allowOrigins.size() > 1 || (!"*".equals(first) && first.endsWith("*"));
    }

    private static boolean corsAllows(List<String> allowed, String value) {
        return allowed != null && allowed.stream()
                .anyMatch(item -> item != null && ("*".equals(item) || item.equalsIgnoreCase(value)));
    }

    private static boolean corsAllowsEvery(List<String> allowed, String requestedHeaders) {
        if (requestedHeaders == null || requestedHeaders.isBlank()) {
            return true;
        }
        for (String header : requestedHeaders.split(",")) {
            if (!header.isBlank() && !corsAllows(allowed, header.trim())) {
                return false;
            }
        }
        return true;
    }

    private static String matchingCorsOrigin(List<String> allowedOrigins, String requestOrigin) {
        if (allowedOrigins == null || requestOrigin == null) {
            return null;
        }
        for (String allowedOrigin : allowedOrigins) {
            if ("*".equals(allowedOrigin)) {
                return "*";
            }
            if (allowedOrigin != null && (allowedOrigin.equals(requestOrigin)
                    || (allowedOrigin.endsWith("*")
                    && requestOrigin.startsWith(allowedOrigin.substring(0, allowedOrigin.length() - 1))))) {
                return requestOrigin;
            }
        }
        return null;
    }

    private static void putCorsListHeader(Response.ResponseBuilder response, String headerName,
                                          List<String> values) {
        String list = corsList(values);
        if (!list.isEmpty()) {
            response.header(headerName, list);
        }
    }

    /** A configured list as a CORS header value: its entries joined with a bare comma, null ones left out. */
    private static String corsList(List<String> values) {
        return values == null ? "" : values.stream().filter(Objects::nonNull).collect(Collectors.joining(","));
    }

    private Response dispatchV2(String httpMethod, String apiId, String stageName,
                                String proxy, HttpHeaders headers, UriInfo uriInfo,
                                byte[] body, String region) {
        // disableExecuteApiEndpoint is enforced here rather than in the caller because both the
        // host-based route (*.execute-api.localhost.*, already rejected by ApiGatewayExecuteApiHostFilter)
        // and the direct /execute-api/{apiId}/{stage}/... route land here. Checking at the single
        // choke point keeps the two entry points from disagreeing about whether an API is invokable.
        // A missing API is not this method's error to report — findMatchingRoute below 404s.
        Api api = null;
        try {
            api = apiGatewayV2Service.getApi(region, apiId);
            if (api.isDisableExecuteApiEndpoint()) {
                return executeApiEndpointDisabled();
            }
        } catch (AwsException e) {
            LOG.debugv(e, "HTTP API lookup failed before execute-api dispatch: apiId={0}, region={1}",
                    apiId, region);
        }

        String path = "/" + (proxy == null ? "" : proxy);
        Api.Cors cors = api == null ? null : api.getCorsConfiguration();

        Route route = apiGatewayV2Service.findMatchingRoute(region, apiId, httpMethod, path);
        if (route == null && cors != null && "OPTIONS".equalsIgnoreCase(httpMethod)) {
            // A preflight no route matches is API Gateway's to answer. One a route matches (an
            // OPTIONS or ANY route, $default) goes through it, authorizer and integration, and gets
            // the preflight headers on whatever answers (measured).
            return withHttpApiCors(cors, httpMethod, headers,
                    Response.noContent().type(MediaType.TEXT_PLAIN_TYPE).build());
        }
        // A route without a target answers as an unmatched one, with no CORS header (measured).
        if (route == null || route.getTarget() == null) {
            return Response.status(404)
                    .entity(jsonMessage("Not Found"))
                    .type(MediaType.APPLICATION_JSON).build();
        }
        return withHttpApiCors(cors, httpMethod, headers, dispatchMatchedRouteV2(route, httpMethod, apiId, stageName,
                path, headers, uriInfo, body, region));
    }

    private Response dispatchMatchedRouteV2(Route route, String httpMethod, String apiId, String stageName,
                                            String path, HttpHeaders headers, UriInfo uriInfo, byte[] body,
                                            String region) {
        Map<String, String> stageVariables = apiGatewayV2Service.getStageVariables(region, apiId, stageName);

        // A route carries exactly one authorizationType, so AWS_IAM, JWT and CUSTOM are mutually
        // exclusive branches. AWS_IAM was previously absent here, which let an unsigned request
        // through to the integration as if the route were NONE.
        ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity = null;
        if ("AWS_IAM".equalsIgnoreCase(route.getAuthorizationType())) {
            ExecuteApiSigV4Authorizer.Result iamResult =
                    sigV4Authorizer.authorize(httpMethod, headers, uriInfo, body, routeContext.signedRequestPath());
            if (!iamResult.authorized()) {
                return httpApiIamRejection(iamResult);
            }
            // "API Gateway invokes your API route only if the client has execute-api permission for the route":
            // the verified caller's own policies are asked, an HTTP API holding no resource policy.
            String refusal = resourcePolicy == null ? null : resourcePolicy.routeRefusal(
                    buildMethodArn(region, apiId, stageName, httpMethod, path),
                    AccountResolver.SIGV4_SCHEME + " Credential=" + iamResult.credential());
            if (refusal != null) {
                LOG.debugv("execute-api AWS_IAM refused an HTTP API request: {0}", refusal);
                return httpApiForbidden();
            }
            iamIdentity = iamResult.identity();
        }

        Map<String, String> jwtClaims = null;
        List<String> jwtScopes = null;
        if ("JWT".equalsIgnoreCase(route.getAuthorizationType()) && route.getAuthorizerId() != null) {
            JwtAuthorizerResult jwtResult = enforceJwtAuthorizer(region, apiId, route, headers, uriInfo);
            if (jwtResult.errorResponse() != null) return jwtResult.errorResponse();
            jwtClaims = jwtResult.claims();
            jwtScopes = jwtResult.scopes();
        }

        ObjectNode lambdaAuthorizerContext = null;
        if ("CUSTOM".equalsIgnoreCase(route.getAuthorizationType()) && route.getAuthorizerId() != null) {
            RequestAuthorizerResult requestResult =
                    enforceRequestAuthorizerV2(region, apiId, stageName, route, httpMethod, path,
                            headers, uriInfo, stageVariables);
            if (requestResult.errorResponse() != null) {
                return requestResult.errorResponse();
            }
            lambdaAuthorizerContext = requestResult.context();
        }

        // target is "integrations/{integrationId}"
        String integrationId = route.getTarget().startsWith("integrations/")
                ? route.getTarget().substring("integrations/".length()) : route.getTarget();

        io.floci.aws.services.apigatewayv2.model.Integration integration;
        try {
            integration = apiGatewayV2Service.getIntegration(region, apiId, integrationId);
        } catch (AwsException e) {
            return Response.status(500)
                    .entity(jsonMessage("Integration not found: " + integrationId))
                    .type(MediaType.APPLICATION_JSON).build();
        }

        String integrationType = integration.getIntegrationType();
        if (integrationType == null || integrationType.isEmpty()) integrationType = "AWS_PROXY";

        if ("HTTP_PROXY".equalsIgnoreCase(integrationType)) {
            return dispatchHttpProxyV2(integration, route, httpMethod, path, headers, uriInfo, body,
                    apiId, stageName, stageVariables, jwtClaims, lambdaAuthorizerContext, region);
        }

        if (integration.getIntegrationSubtype() != null && !integration.getIntegrationSubtype().isEmpty()) {
            return dispatchAwsServiceV2(integration, route, httpMethod, path, headers, uriInfo, body,
                    apiId, stageName, stageVariables, jwtClaims, lambdaAuthorizerContext, region);
        }

        String functionName = functionNameFromUri(integration.getIntegrationUri());
        if (functionName == null) {
            return Response.status(500)
                    .entity(jsonMessage("Cannot resolve function from URI: " + integration.getIntegrationUri()))
                    .type(MediaType.APPLICATION_JSON).build();
        }

        String requestId = UUID.randomUUID().toString();
        boolean payloadV1 = "1.0".equals(integration.getPayloadFormatVersion());
        String eventJson = payloadV1
                ? buildV1ProxyEvent(httpMethod, path, route.getRouteKey(),
                        apiId, region, stageName, stageVariables, headers, uriInfo, body, requestId,
                        jwtClaims, jwtScopes, lambdaAuthorizerContext, iamIdentity)
                : buildV2ProxyEvent(httpMethod, path, route.getRouteKey(),
                        apiId, region, stageName, headers, uriInfo, body, requestId, jwtClaims, jwtScopes,
                        lambdaAuthorizerContext, iamIdentity, stageVariables);

        LOG.debugv("execute-api v2: {0} {1}/{2}{3} → Lambda {4}", httpMethod, apiId, stageName, path, functionName);

        try {
            InvokeResult result = lambdaService.invokeTarget(region, functionName,
                    eventJson.getBytes(), InvocationType.RequestResponse);
            return buildProxyResponse(result, true, !payloadV1);
        } catch (AwsException e) {
            // Measured: API Gateway answers an invocation Lambda refuses itself, with the CORS
            // headers like any response to the route: 503 when Lambda throttles it, 500 otherwise (a
            // function that is gone, or one API Gateway may not invoke).
            LOG.debugv("execute-api v2: invoking {0} failed: {1}", functionName, e.getMessage());
            boolean throttled = e.getHttpStatus() == 429;
            return throttled ? httpApiError(503, "Service Unavailable") : httpApiError(500, "Internal Server Error");
        }
    }

    /**
     * Runs an integration subtype's AWS service action with the request parameters mapped from the
     * request, and answers 200 with the action's result, or the action's error and status.
     */
    private Response dispatchAwsServiceV2(io.floci.aws.services.apigatewayv2.model.Integration integration,
                                          Route route, String httpMethod, String path,
                                          HttpHeaders headers, UriInfo uriInfo, byte[] body,
                                          String apiId, String stageName, Map<String, String> stageVariables,
                                          Map<String, String> jwtClaims, ObjectNode lambdaAuthorizerContext,
                                          String region) {
        IntegrationSubtype subtype = IntegrationSubtype.fromName(integration.getIntegrationSubtype()).orElse(null);
        if (subtype == null || !subtype.isInvocable()) {
            LOG.warnv("execute-api v2: integration subtype {0} is not implemented",
                    integration.getIntegrationSubtype());
            return httpApiError(500, "Internal Server Error");
        }

        Map<String, String> requestHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : headers.getRequestHeaders().entrySet()) {
            if (!e.getValue().isEmpty()) {
                requestHeaders.put(e.getKey(), String.join(",", e.getValue()));
            }
        }
        Map<String, String> queryParams = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : ResteasyRequests.queryParameters(uriInfo).entrySet()) {
            if (!e.getValue().isEmpty()) {
                queryParams.put(e.getKey(), String.join(",", e.getValue()));
            }
        }
        Map<String, String> pathParams = extractV2PathParams(route.getRouteKey(), path);
        Map<String, Object> claims = jwtClaims != null ? Map.copyOf(jwtClaims) : Map.of();
        Map<String, Object> authorizerContext = lambdaAuthorizerContext == null
                ? Map.of() : objectMapper.convertValue(lambdaAuthorizerContext, MAP_TYPE);
        String requestId = routeContext.requestId(headers);
        io.floci.aws.services.apigatewayv2.proxy.RequestContext ctx =
                new io.floci.aws.services.apigatewayv2.proxy.RequestContext(
                        apiId, stageName, httpMethod, path, pathParams.getOrDefault("proxy", ""),
                        route.getRouteKey(), requestId, routeContext.sourceIp(),
                        requestHeaders, queryParams, pathParams, body, claims, authorizerContext);

        String hostRegion = region != null ? region : regionResolver.getDefaultRegion();
        Map<String, String> contextVariables =
                httpApiContextVariables(apiId, stageName, httpMethod, path, route, requestId, hostRegion, headers);

        LOG.debugv("execute-api v2: {0} {1}/{2}{3} → {4}", httpMethod, apiId, stageName, path,
                subtype.subtypeName());

        try {
            Map<String, String> parameters = awsServiceIntegrationMapper.resolveParameters(subtype,
                    integration.getRequestParameters(), ctx.withVariables(stageVariables, contextVariables));
            String serviceRegion = parameters.get(IntegrationSubtype.REGION_PARAMETER);
            if (serviceRegion == null || serviceRegion.isEmpty()) {
                serviceRegion = hostRegion;
            }
            ObjectNode actionRequest = awsServiceIntegrationMapper.actionRequest(subtype, parameters);
            // An HTTP API's credentialsArn is stored and not enforced, and no invocable subtype calls a service that
            // checks its caller.
            Response serviceResponse = serviceRouter.invoke(subtype.service(), subtype.action(), actionRequest,
                    serviceRegion, IntegrationCaller.NOBODY);
            Object entity = serviceResponse.getEntity();
            if (serviceResponse.getStatus() >= 300) {
                String code = entity instanceof AwsErrorResponse error ? error.type() : "InternalFailure";
                String message = entity instanceof AwsErrorResponse error ? error.message() : null;
                return awsServiceErrorV2(code, message, serviceResponse.getStatus(), requestId);
            }
            JsonNode result = entity instanceof JsonNode node ? node : objectMapper.valueToTree(entity);
            return Response.ok(awsServiceIntegrationMapper.actionResponse(subtype, result, requestId).toString())
                    .type(MediaType.APPLICATION_JSON).build();
        } catch (AwsException e) {
            return awsServiceErrorV2(e.getErrorCode(), e.getMessage(), e.getHttpStatus(), requestId);
        }
    }

    /** The {@code $context.<name>} values an HTTP API parameter mapping can read for this request. */
    private Map<String, String> httpApiContextVariables(String apiId, String stageName, String httpMethod,
                                                        String path, Route route, String requestId,
                                                        String region, HttpHeaders headers) {
        GatewayContextValues values = gatewayContextValues(apiId, region, headers);
        Map<String, String> contextVariables = new LinkedHashMap<>();
        contextVariables.put("accountId", values.accountId());
        contextVariables.put("apiId", apiId);
        contextVariables.put("domainName", values.domainName());
        contextVariables.put("domainPrefix", values.domainPrefix());
        contextVariables.put("extendedRequestId", requestId);
        contextVariables.put("httpMethod", httpMethod);
        contextVariables.put("path", ("$default".equals(stageName) ? "" : "/" + stageName) + path);
        contextVariables.put("protocol", "HTTP/1.1");
        contextVariables.put("requestTime", values.requestTime());
        contextVariables.put("requestTimeEpoch", Long.toString(values.requestTimeEpoch()));
        contextVariables.put("routeKey", route.getRouteKey());
        contextVariables.put("stage", stageName);
        return contextVariables;
    }

    private Response awsServiceErrorV2(String code, String message, int status, String requestId) {
        return Response.status(status)
                .entity(awsServiceIntegrationMapper.actionError(code, message, status, requestId).toString())
                .type(MediaType.APPLICATION_JSON).build();
    }

    /** REST integrations default to AWS's 29s and may opt out of backend TLS verification. */
    private HttpProxyInvoker.ProxyOptions proxyOptions(GatewayResponseScope scope, Integration integration) {
        long timeoutMillis = integration.getTimeoutInMillis() != null
                ? integration.getTimeoutInMillis() : 29_000L;
        boolean insecure = integration.getTlsConfig() != null
                && integration.getTlsConfig().isInsecureSkipVerification();
        return new HttpProxyInvoker.ProxyOptions(Duration.ofMillis(timeoutMillis), insecure,
                apiGatewayService.clientIdentity(scope.region(), scope.stage()));
    }

    private Response dispatchHttpProxyV2(io.floci.aws.services.apigatewayv2.model.Integration integration,
                                          Route route, String httpMethod, String path,
                                          HttpHeaders headers, UriInfo uriInfo, byte[] body,
                                          String apiId, String stageName, Map<String, String> stageVariables,
                                          Map<String, String> jwtClaims, ObjectNode lambdaAuthorizerContext,
                                          String region) {
        // CDK HttpAlbIntegration sets integrationUri to an ALB listener ARN. Resolve it
        // to the listener's bound localhost port so HttpProxyInvoker (which assumes a
        // concrete http(s) URL) can forward through the listener's data plane.
        io.floci.aws.services.apigatewayv2.model.Integration effective = integration;
        String integrationUri = integration.getIntegrationUri();
        if (integrationUri != null) {
            Matcher m = ELB_LISTENER_ARN.matcher(integrationUri);
            if (m.matches()) {
                String albRegion = m.group(1);
                AlbListenerEndpoint listenerEndpoint = resolveAlbListenerEndpoint(albRegion, integrationUri);
                if (listenerEndpoint == null) {
                    LOG.warnv("ALB listener ARN unresolvable for v2 integration: {0}", integrationUri);
                    return Response.status(502)
                            .entity(jsonMessage("Bad Gateway: cannot resolve ALB listener: " + integrationUri))
                            .type(MediaType.APPLICATION_JSON).build();
                }
                String resolvedUrl = "http://127.0.0.1:" + listenerEndpoint.port() + proxyTargetPath(path, uriInfo, stageName);
                effective = withResolvedUriAndHost(integration, resolvedUrl, listenerEndpoint.host());
                LOG.debugv("ALB integration: listener {0} → {1}", integrationUri, resolvedUrl);
            } else if (isCloudMapIntegration(integration)) {
                Response vpcLinkError = validateVpcLinkV2(region, integration);
                if (vpcLinkError != null) {
                    return vpcLinkError;
                }
                CloudMapInstanceResolver.Endpoint instance;
                try {
                    instance = cloudMapInstanceResolver.pickInstance(integrationUri, region).orElse(null);
                } catch (AwsException e) {
                    LOG.warnv("Cloud Map service unresolvable for v2 integration: {0}: {1}",
                            integrationUri, e.getMessage());
                    return Response.status(502)
                            .entity(jsonMessage("Bad Gateway: cannot resolve Cloud Map service: " + integrationUri))
                            .type(MediaType.APPLICATION_JSON).build();
                }
                if (instance == null) {
                    LOG.debugv("Cloud Map service {0} has no healthy instance to route to", integrationUri);
                    return httpApiError(503, "Service Unavailable");
                }
                String resolvedUrl = "http://" + instance.address() + ":" + instance.port() + proxyTargetPath(path, uriInfo, stageName);
                effective = withResolvedUri(integration, resolvedUrl);
                LOG.debugv("Cloud Map integration: {0} → {1}:{2}", integrationUri, instance.address(), instance.port());
            }
        }

        // Same two views of the inbound data as the REST proxy path: the multi-value maps are what
        // reaches the backend, so "?tag=a&tag=b" stays two parameters, while the joined single-value
        // maps are the lookup surface for $request.header.X / $request.querystring.X, which resolve
        // to one value in AWS.
        Map<String, List<String>> multiValueHeaders = new LinkedHashMap<>();
        Map<String, String> requestHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : headers.getRequestHeaders().entrySet()) {
            if (e.getValue().isEmpty()) {
                continue;
            }
            multiValueHeaders.put(e.getKey(), List.copyOf(e.getValue()));
            requestHeaders.put(e.getKey(), String.join(",", e.getValue()));
        }
        Map<String, List<String>> multiValueQueryParams = new LinkedHashMap<>();
        Map<String, String> queryParams = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : ResteasyRequests.queryParameters(uriInfo).entrySet()) {
            if (e.getValue().isEmpty()) {
                continue;
            }
            multiValueQueryParams.put(e.getKey(), List.copyOf(e.getValue()));
            queryParams.put(e.getKey(), String.join(",", e.getValue()));
        }
        Map<String, String> pathParams = extractV2PathParams(route.getRouteKey(), path);
        String rawPath = rawStagelessPath(path, rawRequestPath(uriInfo));
        Map<String, String> rawPathParams = rawPath == null ? Map.of() : extractV2PathParams(route.getRouteKey(), rawPath);

        // Reuses the claims dispatchV2 already verified via enforceJwtAuthorizer, rather than
        // independently re-extracting a token and re-parsing it here: extractBearerToken only
        // reads the Authorization header, ignoring the authorizer's configured identitySource
        // (which - see HttpApiJwtAuthorizerQuerystringTest - can be a querystring parameter). A
        // caller passing a valid token via the configured source plus an unrelated Bearer header
        // would otherwise have $context.authorizer.claims.* resolve from the unverified header
        // token instead of the one the authorizer actually checked.
        Map<String, Object> claims = jwtClaims != null ? Map.copyOf(jwtClaims) : Map.of();
        Map<String, Object> authorizerContext = lambdaAuthorizerContext == null
                ? Map.of() : objectMapper.convertValue(lambdaAuthorizerContext, MAP_TYPE);

        String sourceIp = routeContext.sourceIp();
        // $request.header.* mappings keep the caller's values; only what reaches the backend changes.
        Map<String, List<String>> backendHeaders = HttpApiForwardedHeaders.apply(multiValueHeaders, sourceIp,
                routeContext.localIp(), headers.getHeaderString("Host"), isSecureTransport(uriInfo) ? "https" : "http");
        String requestId = routeContext.requestId(headers);
        io.floci.aws.services.apigatewayv2.proxy.RequestContext ctx =
                new io.floci.aws.services.apigatewayv2.proxy.RequestContext(
                        apiId, stageName, httpMethod, path,
                        pathParams.getOrDefault("proxy", ""), route.getRouteKey(),
                        requestId, sourceIp,
                        requestHeaders, queryParams, pathParams, body,
                        claims, authorizerContext, backendHeaders, multiValueQueryParams, rawPathParams)
                        .withVariables(stageVariables, httpApiContextVariables(apiId, stageName, httpMethod, path,
                                route, requestId, region != null ? region : regionResolver.getDefaultRegion(),
                                headers));

        LOG.debugv("execute-api v2: {0} {1}/{2}{3} → HTTP_PROXY {4}",
                httpMethod, apiId, stageName, path, effective.getIntegrationUri());

        io.floci.aws.services.apigatewayv2.proxy.ProxyResult result = responseParameterMapper.apply(
                integration.getResponseParameters(), httpProxyInvoker.invoke(effective, ctx), ctx);

        Response.ResponseBuilder rb = Response.status(result.statusCode());
        if (result.body() != null) rb.entity(result.body());
        if (result.headers() != null) {
            for (Map.Entry<String, List<String>> e : result.headers().entrySet()) {
                if ("x-amzn-RequestId".equalsIgnoreCase(e.getKey())) {
                    continue;
                }
                for (String value : e.getValue()) {
                    rb.header(e.getKey(), value);
                }
            }
        }
        return rb.header("x-amzn-RequestId", requestId).build();
    }

    private static boolean isCloudMapIntegration(
            io.floci.aws.services.apigatewayv2.model.Integration integration) {
        return "VPC_LINK".equalsIgnoreCase(integration.getConnectionType())
                && CloudMapInstanceResolver.isServiceArn(integration.getIntegrationUri());
    }

    /**
     * The HTTP API counterpart of {@link #validateVpcLink}: a {@code VPC_LINK} integration must name
     * a v2 VPC link that exists and is {@code AVAILABLE}, with the same statuses and messages.
     */
    private Response validateVpcLinkV2(String region,
            io.floci.aws.services.apigatewayv2.model.Integration integration) {
        VpcLinkFailure failure = checkVpcLink(region, integration.getConnectionId(), false);
        return failure == null ? null : httpApiError(failure.status(), failure.message());
    }

    /** Returns listener endpoint details, or null if the ARN is unknown or lookups fail. */
    private AlbListenerEndpoint resolveAlbListenerEndpoint(String region, String listenerArn) {
        try {
            List<Listener> matches = elbV2Service.describeListeners(region, null, List.of(listenerArn));
            if (matches.isEmpty()) return null;
            Listener listener = matches.get(0);
            List<LoadBalancer> loadBalancers = elbV2Service.describeLoadBalancers(
                    region, List.of(listener.getLoadBalancerArn()), null, null, null);
            if (loadBalancers.isEmpty()) return null;
            return new AlbListenerEndpoint(listener.getPort(), loadBalancers.get(0).getDnsName());
        } catch (Exception e) {
            LOG.warnv("describeListeners failed for {0}: {1}", listenerArn, e.getMessage());
            return null;
        }
    }

    private record AlbListenerEndpoint(int port, String host) {}

    /** Shallow copy with {@code integrationUri} replaced; never mutate the stored Integration. */
    private static io.floci.aws.services.apigatewayv2.model.Integration withResolvedUri(
            io.floci.aws.services.apigatewayv2.model.Integration original, String targetUri) {
        io.floci.aws.services.apigatewayv2.model.Integration copy =
                new io.floci.aws.services.apigatewayv2.model.Integration(original);
        copy.setIntegrationUri(targetUri);
        return copy;
    }

    private static io.floci.aws.services.apigatewayv2.model.Integration withResolvedUriAndHost(
            io.floci.aws.services.apigatewayv2.model.Integration original, String targetUri, String host) {
        io.floci.aws.services.apigatewayv2.model.Integration copy = withResolvedUri(original, targetUri);
        Map<String, String> requestParameters = new LinkedHashMap<>();
        if (copy.getRequestParameters() != null) {
            requestParameters.putAll(copy.getRequestParameters());
        }
        requestParameters.put("overwrite:header.Host", host);
        copy.setRequestParameters(requestParameters);
        return copy;
    }

    /**
     * Captures path parameters from a route key like {@code "ANY /wallet/{proxy+}"} matched
     * against an actual path. Compiled regexes are cached per route key so the regex is
     * built once and reused on every subsequent request to that route.
     */
    static Map<String, String> extractV2PathParams(String routeKey, String actualPath) {
        if (routeKey == null) return Map.of();
        String[] parts = routeKey.split("\\s+", 2);
        if (parts.length != 2) return Map.of();
        String template = parts[1];

        CompiledRouteTemplate compiled = ROUTE_TEMPLATE_PATTERNS.computeIfAbsent(
                template, ApiGatewayExecuteController::compileRouteTemplate);
        Matcher m = compiled.pattern().matcher(actualPath);
        if (!m.matches()) return Map.of();

        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < compiled.parameterNames().size(); i++) {
            result.put(compiled.parameterNames().get(i), m.group(i + 1));
        }
        return result;
    }

    /** Cache of compiled route-template patterns keyed by the raw template (e.g. {@code "/wallet/{proxy+}"}). */
    private static final ConcurrentHashMap<String, CompiledRouteTemplate> ROUTE_TEMPLATE_PATTERNS =
            new ConcurrentHashMap<>();

    /** Extracts parameter names from a route template; the pattern itself is constant. */
    private static final Pattern ROUTE_PARAM_NAMES =
            Pattern.compile("\\{([a-zA-Z_][a-zA-Z0-9_]*)\\+?\\}");

    private static CompiledRouteTemplate compileRouteTemplate(String template) {
        List<String> parameterNames = new ArrayList<>();
        StringBuilder regex = new StringBuilder("^");
        Matcher parameters = ROUTE_PARAM_NAMES.matcher(template);
        int literalStart = 0;
        while (parameters.find()) {
            regex.append(Pattern.quote(template.substring(literalStart, parameters.start())));
            regex.append(parameters.group().endsWith("+}") ? "(.+)" : "([^/]+)");
            parameterNames.add(parameters.group(1));
            literalStart = parameters.end();
        }
        regex.append(Pattern.quote(template.substring(literalStart))).append('$');
        return new CompiledRouteTemplate(Pattern.compile(regex.toString()), List.copyOf(parameterNames));
    }

    private record CompiledRouteTemplate(Pattern pattern, List<String> parameterNames) {}

    // Mirrors AuthorizerResult's shape (used by the v1/REST CUSTOM-authorizer path) for the same
    // reason: a null errorResponse means "authorized, proceed", and claims (when non-null) is what
    // the caller threads through to buildV2ProxyEvent so requestContext.authorizer.jwt.claims is
    // actually populated - previously this information was parsed and validated, then discarded.
    // scopes is the validated token's full scope list when the route carries authorizationScopes,
    // and null otherwise - real API Gateway only surfaces jwt.scopes on scoped routes (measured
    // 2026-08, see enforceJwtAuthorizer).
    private record JwtAuthorizerResult(Response errorResponse, Map<String, String> claims, List<String> scopes) {
        JwtAuthorizerResult(Response errorResponse, Map<String, String> claims) {
            this(errorResponse, claims, null);
        }
    }

    private Optional<Authorizer> findV2Authorizer(String region, String apiId, String authorizerId) {
        try {
            return Optional.of(apiGatewayV2Service.getAuthorizer(region, apiId, authorizerId));
        } catch (AwsException e) {
            return Optional.empty();
        }
    }

    private JwtAuthorizerResult enforceJwtAuthorizer(String region, String apiId, Route route, HttpHeaders headers,
                                          UriInfo uriInfo) {
        Authorizer authorizer = findV2Authorizer(region, apiId, route.getAuthorizerId()).orElse(null);
        if (authorizer == null) {
            return new JwtAuthorizerResult(Response.status(500)
                    .entity(jsonMessage("Authorizer not found"))
                    .type(MediaType.APPLICATION_JSON).build(), null);
        }

        String token = extractToken(authorizer, headers, uriInfo);
        if (token == null) {
            return new JwtAuthorizerResult(Response.status(401)
                    .entity(jsonMessage("Unauthorized"))
                    .type(MediaType.APPLICATION_JSON).build(), null);
        }

        // Signature verification happens before anything in the payload is trusted (including the
        // exp/iss/aud checks below) - a claim from an unverified token proves nothing about who
        // sent it. Mirrors what real API Gateway's JWT authorizer does against the issuer's real
        // JWKS; failure here (bad signature, unreachable issuer, unsupported alg) is a 401 the same
        // as any other rejection, not a fallback to unverified acceptance.
        String configuredIssuer = authorizer.getJwtConfiguration() != null
                ? authorizer.getJwtConfiguration().issuer() : null;
        try {
            jwtSignatureVerifier.verify(token, configuredIssuer);
        } catch (JwtSignatureVerifier.JwtVerificationException e) {
            LOG.debugv("JWT signature verification failed for API {0}: {1}", apiId, e.getMessage());
            return new JwtAuthorizerResult(Response.status(401)
                    .entity(jsonMessage("Unauthorized"))
                    .type(MediaType.APPLICATION_JSON).build(), null);
        }

        JwtClaims claims = parseJwtClaims(token);
        if (claims == null) {
            return new JwtAuthorizerResult(Response.status(401)
                    .entity(jsonMessage("Unauthorized"))
                    .type(MediaType.APPLICATION_JSON).build(), null);
        }

        if (claims.exp > 0 && claims.exp < System.currentTimeMillis() / 1000) {
            return new JwtAuthorizerResult(Response.status(401)
                    .entity(jsonMessage("The incoming token has expired"))
                    .type(MediaType.APPLICATION_JSON).build(), null);
        }

        if (authorizer.getJwtConfiguration() != null) {
            String issuer = authorizer.getJwtConfiguration().issuer();
            if (issuer != null && !issuer.isBlank() && !issuer.equals(claims.iss)) {
                return new JwtAuthorizerResult(Response.status(401)
                        .entity(jsonMessage("Unauthorized"))
                        .type(MediaType.APPLICATION_JSON).build(), null);
            }

            List<String> audiences = authorizer.getJwtConfiguration().audience();
            if (audiences != null && !audiences.isEmpty()) {
                if (!audienceMatches(audiences, claims)) {
                    return new JwtAuthorizerResult(Response.status(401)
                            .entity(jsonMessage("Unauthorized"))
                            .type(MediaType.APPLICATION_JSON).build(), null);
                }
            }
        }

        // Measured API Gateway behavior (2026-08, Cognito-backed HTTP API): a route with
        // authorizationScopes rejects tokens whose scp/scope claim matches none of them with
        // 403 {"message":"Forbidden"}, and surfaces the token's FULL scope list (not the
        // intersection with the route's scopes) as jwt.scopes. Routes without
        // authorizationScopes render jwt.scopes as null even when the token carries scopes.
        List<String> routeScopes = route.getAuthorizationScopes();
        List<String> tokenScopes = null;
        if (routeScopes != null && !routeScopes.isEmpty()) {
            tokenScopes = claims.scopes;
            if (tokenScopes == null || tokenScopes.stream().noneMatch(routeScopes::contains)) {
                return new JwtAuthorizerResult(Response.status(403)
                        .entity(jsonMessage("Forbidden"))
                        .type(MediaType.APPLICATION_JSON).build(), null);
            }
        }

        return new JwtAuthorizerResult(null, claims.raw, tokenScopes); // authorized
    }

    // ──────────────────────────── AWS_IAM (SigV4) rejections ────────────────────────────

    private record RestIamError(String errorType, String message, GatewayResponseType responseType) {}

    /**
     * Renders a failed AWS_IAM check the way a REST API does: always {@code 403}, with the message
     * and {@code x-amzn-ErrorType} AWS pairs with that class of failure. The signature-mismatch body
     * omits the canonical-string dump real AWS appends, which is a debugging aid rather than part of
     * the contract; the reason is logged instead.
     */
    private Response restIamRejection(GatewayResponseScope scope, ExecuteApiSigV4Authorizer.Result result) {
        LOG.debugv("execute-api AWS_IAM rejected a REST request: {0} ({1})",
                result.failure(), result.detail());
        RestIamError error = switch (result.failure()) {
            case MISSING -> new RestIamError("MissingAuthenticationTokenException",
                    "Missing Authentication Token", GatewayResponseType.MISSING_AUTHENTICATION_TOKEN);
            case MALFORMED -> new RestIamError("IncompleteSignatureException",
                    "Incomplete Signature", GatewayResponseType.INVALID_SIGNATURE);
            case UNKNOWN_KEY -> new RestIamError("UnrecognizedClientException",
                    "The security token included in the request is invalid.", GatewayResponseType.ACCESS_DENIED);
            // AWS drops the period when a session token came and does not fit the key.
            case INVALID_TOKEN -> new RestIamError("UnrecognizedClientException",
                    "The security token included in the request is invalid", GatewayResponseType.ACCESS_DENIED);
            case EXPIRED -> new RestIamError("InvalidSignatureException",
                    "Signature expired", GatewayResponseType.EXPIRED_TOKEN);
            case MISMATCH -> new RestIamError("InvalidSignatureException",
                    "The request signature we calculated does not match the signature you provided."
                            + " Check your AWS Secret Access Key and signing method.",
                    GatewayResponseType.INVALID_SIGNATURE);
        };
        return gatewayResponseBuilder(scope, error.responseType(), 403, error.message(), null)
                .header("x-amzn-ErrorType", error.errorType())
                .build();
    }

    /**
     * Renders an execute-api request that reached no method the way a REST API does.
     *
     * <p>AWS resolves the path and the method as one step, so "no such path" and "a path whose
     * resources declare no usable method" are the same failure and share one response: {@code 403}
     * with {@code MissingAuthenticationTokenException}, never {@code 404} or {@code 405}. This is
     * the well-known "Missing Authentication Token" result of calling a REST API with the wrong
     * verb. Captured against a real REST API in us-west-2; the cases are pinned in
     * {@code ApiGatewayNoMatchIntegrationTest}.
     *
     * <p>HTTP APIs are unaffected: they answer an unmatched route with {@code 404}
     * {@code {"message":"Not Found"}}, which the v2 dispatch path continues to do.
     *
     * <p>Being gateway-generated, the answer is shaped by the API's
     * {@code MISSING_AUTHENTICATION_TOKEN} (or {@code DEFAULT_4XX}) gateway response.
     */
    private Response restNoMatch(GatewayResponseScope scope) {
        return gatewayResponseBuilder(scope, GatewayResponseType.MISSING_AUTHENTICATION_TOKEN, 403,
                "Missing Authentication Token", null)
                .header("x-amzn-ErrorType", "MissingAuthenticationTokenException")
                .build();
    }

    /**
     * HTTP APIs collapse every IAM failure into {@code 403 {"message":"Forbidden"}} rather than
     * naming the reason, matching both real AWS and the JWT/REQUEST authorizer rejections above.
     * The specific reason is logged so a caller debugging a local 403 can still find it.
     */
    private Response httpApiIamRejection(ExecuteApiSigV4Authorizer.Result result) {
        LOG.debugv("execute-api AWS_IAM rejected an HTTP API request: {0} ({1})",
                result.failure(), result.detail());
        return httpApiForbidden();
    }

    /** An HTTP API's answer to a call IAM authorization refuses, whatever the reason. */
    private Response httpApiForbidden() {
        return Response.status(403)
                .entity(jsonMessage("Forbidden"))
                .type(MediaType.APPLICATION_JSON).build();
    }

    // ──────────────────────────── HTTP API v2 Lambda REQUEST authorizer ────────────────────────────

    // A null errorResponse means authorized, as in JwtAuthorizerResult.
    private record RequestAuthorizerResult(Response errorResponse, ObjectNode context) {}

    /**
     * Enforces a Lambda REQUEST authorizer on an HTTP API (v2) route.
     * Supports both payload format versions (1.0 and 2.0) and simple responses.
     *
     * @return a result whose errorResponse is null when authorized
     */
    private RequestAuthorizerResult enforceRequestAuthorizerV2(String region, String apiId, String stageName,
                                                Route route, String httpMethod, String path,
                                                HttpHeaders headers, UriInfo uriInfo,
                                                Map<String, String> stageVariables) {
        Authorizer authorizer = findV2Authorizer(region, apiId, route.getAuthorizerId()).orElse(null);
        if (authorizer == null) {
            return new RequestAuthorizerResult(Response.status(500)
                    .entity(jsonMessage("Authorizer not found"))
                    .type(MediaType.APPLICATION_JSON).build(), null);
        }

        if (!"REQUEST".equalsIgnoreCase(authorizer.getAuthorizerType())) {
            return new RequestAuthorizerResult(null, null); // Not a REQUEST authorizer — skip
        }

        String payloadFormatVersion = authorizer.getAuthorizerPayloadFormatVersion();
        boolean formatTwo = "2.0".equals(payloadFormatVersion);
        ObjectNode event = formatTwo
                ? buildRequestAuthorizerEventV2(httpMethod, path, route.getRouteKey(),
                        apiId, stageName, region, headers, uriInfo, stageVariables)
                : buildRequestAuthorizerEventV1(httpMethod, path, apiId, stageName,
                        region, headers, uriInfo, stageVariables);
        ((ObjectNode) event.path("requestContext")).put("routeKey", route.getRouteKey());
        List<String> identityValues = new ArrayList<>();
        List<String> identitySources = authorizer.getIdentitySource();
        if (identitySources != null) {
            for (String source : identitySources) {
                String value = httpApiAuthorizerIdentityValue(event, source);
                if (value == null || value.isEmpty()) {
                    return new RequestAuthorizerResult(Response.status(401)
                            .entity(jsonMessage("Unauthorized"))
                            .type(MediaType.APPLICATION_JSON).build(), null);
                }
                identityValues.add(value);
            }
        }
        if (formatTwo) {
            event.set("identitySource", objectMapper.valueToTree(identityValues));
        } else {
            String identities = String.join(",", identityValues);
            event.put("identitySource", identities);
            event.put("authorizationToken", identities);
        }
        String methodArn = buildMethodArn(region, apiId, stageName, httpMethod, path);
        RequestConnection connection = routeContext.connection(isSecureTransport(uriInfo));
        AuthorizerResultCache<HttpApiAuthorizerKey, JsonNode> results = apiGatewayV2Service.authorizerResults();
        Integer ttl = authorizer.getAuthorizerResultTtlInSeconds();
        // Caching takes an identity source, whose values are what a result is kept under.
        HttpApiAuthorizerKey key = ttl == null || ttl <= 0 || identityValues.isEmpty() ? null
                : new HttpApiAuthorizerKey(
                        new StageScope(regionResolver.getAccountId(), region, apiId, stageName),
                        authorizer.getAuthorizerId(), authorizer.getAuthorizerUri(), payloadFormatVersion,
                        Boolean.TRUE.equals(authorizer.getEnableSimpleResponses()), identitySources, ttl,
                        identityValues);
        JsonNode kept = key == null ? null : results.get(key);
        if (kept != null) {
            return requestAuthorizerDecision(apiId, authorizer, kept.deepCopy(), methodArn, connection);
        }
        try (AuthorizerResultCache.Invocation<JsonNode> pending = key == null ? null : results.beginInvocation(key)) {
            JsonNode response = invokeRequestAuthorizer(region, apiId, authorizer, event);
            if (response == null) {
                return requestAuthorizerFailure();
            }
            RequestAuthorizerResult decision = requestAuthorizerDecision(apiId, authorizer, response, methodArn,
                    connection);
            boolean answered = decision.errorResponse() == null || decision.errorResponse().getStatus() == 403;
            if (pending != null && answered) {
                pending.cache(response.deepCopy());
            }
            return decision;
        }
    }

    private RequestAuthorizerResult requestAuthorizerFailure() {
        return new RequestAuthorizerResult(httpApiError(500, "Internal Server Error"), null);
    }

    /** What the authorizer's function returned, or null when it failed or returned no JSON. */
    private JsonNode invokeRequestAuthorizer(String region, String apiId, Authorizer authorizer, ObjectNode event) {
        // Extract the Lambda function name from the authorizer URI
        String functionName = functionNameFromUri(authorizer.getAuthorizerUri());
        if (functionName == null) {
            LOG.warnv("Cannot extract function name from authorizer URI: {0}", authorizer.getAuthorizerUri());
            return null;
        }

        // Invoke the authorizer Lambda
        InvokeResult invokeResult;
        try {
            invokeResult = lambdaService.invokeTarget(region, functionName,
                    event.toString().getBytes(StandardCharsets.UTF_8), InvocationType.RequestResponse);
        } catch (Exception e) {
            LOG.warnv("Lambda REQUEST authorizer invocation failed for API {0}: {1}", apiId, e.getMessage());
            return null;
        }

        // Check for function error (Lambda threw an exception)
        if (invokeResult.getFunctionError() != null) {
            LOG.warnv("Lambda REQUEST authorizer returned function error for API {0}: {1}",
                    apiId, invokeResult.getFunctionError());
            return null;
        }

        byte[] payload = invokeResult.getPayload();
        if (payload == null || payload.length == 0) {
            LOG.warnv("Lambda REQUEST authorizer returned empty payload for API {0}", apiId);
            return null;
        }
        try {
            return objectMapper.readTree(payload);
        } catch (JacksonException e) {
            LOG.warnv("Failed to parse authorizer response for API {0}: {1}", apiId, e.getMessage());
            return null;
        }
    }

    /**
     * Reads an authorizer's response, new or cached, for one request: a policy is evaluated on the requested method
     * each time, and a simple response allows or denies them all.
     */
    private RequestAuthorizerResult requestAuthorizerDecision(String apiId, Authorizer authorizer, JsonNode response,
                                                              String methodArn, RequestConnection connection) {
        try {
            // Check if simple responses are enabled (format 2.0 feature)
            Boolean enableSimpleResponses = authorizer.getEnableSimpleResponses();
            if (Boolean.TRUE.equals(enableSimpleResponses)) {
                // Simple response format: {"isAuthorized": true/false, "context": {...}}
                JsonNode isAuthorized = response.path("isAuthorized");
                if (isAuthorized.isMissingNode() || isAuthorized.isNull()) {
                    LOG.warnv("Lambda REQUEST authorizer simple response missing isAuthorized for API {0}", apiId);
                    return requestAuthorizerFailure();
                }
                if (!JsonNodes.asBoolean(isAuthorized, false)) {
                    return new RequestAuthorizerResult(Response.status(403)
                            .entity(jsonMessage("Forbidden"))
                            .type(MediaType.APPLICATION_JSON).build(), null);
                }
                return new RequestAuthorizerResult(null, requestAuthorizerContext(response));
            }

            // IAM policy document format
            JsonNode policyDocument = response.path("policyDocument");
            if (policyDocument.isMissingNode() || policyDocument.isNull()) {
                LOG.warnv("Authorizer response missing policyDocument for API {0}", apiId);
                return requestAuthorizerFailure();
            }

            if (!authorizerPolicyEvaluator.permits(policyDocument, methodArn, connection)) {
                return new RequestAuthorizerResult(Response.status(403)
                        .entity(jsonMessage("User is not authorized to access this resource"))
                        .type(MediaType.APPLICATION_JSON).build(), null);
            }

            return new RequestAuthorizerResult(null, requestAuthorizerContext(response));
        } catch (Exception e) {
            LOG.warnv("Failed to evaluate authorizer response for API {0}: {1}", apiId, e.getMessage());
            return requestAuthorizerFailure();
        }
    }

    /**
     * The {@code context} an authorizer response carries, or null when it carries none.
     *
     * <p>Values are not flattened to strings the way the v1/REST path flattens them
     * (extractAuthorizerContext): an HTTP API delivers the context to the backend as JSON, so
     * nested objects survive. A non-object context is treated as absent, as AWS rejects those.
     */
    private ObjectNode requestAuthorizerContext(JsonNode response) {
        JsonNode context = response.path("context");
        return context.isObject() && !context.isEmpty() ? (ObjectNode) context : null;
    }

    private static boolean isSecureTransport(UriInfo uriInfo) {
        return "https".equals(uriInfo.getRequestUri().getScheme());
    }

    /**
     * Builds a REQUEST authorizer event in payload format version 1.0.
     * Compatible with REST API (v1) REQUEST authorizer shape.
     *
     * <p>Package-private so the shape can be asserted directly, the way {@code buildV2ProxyEvent}
     * is.
     */
    ObjectNode buildRequestAuthorizerEventV1(String httpMethod, String path,
                                         String apiId, String stageName, String region,
                                         HttpHeaders headers, UriInfo uriInfo,
                                         Map<String, String> stageVariables) {
        // The JAX-RS {proxy} binding strips a trailing slash before dispatchV2 rebuilds the
        // path, so recover it from the raw request URI for the delivered path fields. methodArn
        // keeps the normalized path, as in the REST authorizer event (see toAuthorizerEvent),
        // because it is matched against IAM-style policy resources where a stray trailing slash
        // would silently fail an authorizer's wildcards. `resource` and requestContext.resourcePath
        // do NOT: an HTTP API has no REST-style resource template, so both are copies of the
        // request path here rather than of a matched resource, and AWS's own 1.0 payload example
        // shows `resource` and `path` carrying the same value.
        String preservedPath = preserveTrailingSlash(path, rawRequestPath(uriInfo));

        ObjectNode event = objectMapper.createObjectNode();
        event.put("version", "1.0");
        event.put("type", "REQUEST");
        event.put("methodArn", buildMethodArn(region, apiId, stageName, httpMethod, path));
        event.put("resource", preservedPath);
        event.put("path", preservedPath);
        event.put("httpMethod", httpMethod);

        putSingleValueHeaders(event, headers.getRequestHeaders());
        putMultiValueHeaders(event, headers.getRequestHeaders());
        putQueryStringParameters(event, uriInfo);
        putMultiValueQueryStringParameters(event, uriInfo);

        event.putObject("pathParameters");
        putStageVariables(event, stageVariables);

        // Request context
        ObjectNode ctx = event.putObject("requestContext");
        ctx.put("accountId", regionResolver.getAccountId());
        ctx.put("apiId", apiId);
        ctx.put("httpMethod", httpMethod);
        ctx.put("path", preservedPath);
        ctx.put("resourcePath", preservedPath);
        ctx.put("stage", stageName);
        ctx.put("requestId", UUID.randomUUID().toString());
        ctx.put("protocol", "HTTP/1.1");
        Instant now = Instant.now();
        ctx.put("requestTime", GATEWAY_REQUEST_TIME.format(now.atZone(ZoneOffset.UTC)));
        ctx.put("requestTimeEpoch", now.toEpochMilli());
        String arnRegion = region != null ? region : regionResolver.getDefaultRegion();
        ctx.put("domainName", AwsEndpoints.executeApiHost(apiId, arnRegion));
        ctx.put("domainPrefix", apiId);
        ObjectNode identity = ctx.putObject("identity");
        identity.put("sourceIp", routeContext.sourceIp());
        identity.put("userAgent", headers.getHeaderString("User-Agent") != null
                ? headers.getHeaderString("User-Agent") : "");
        return event;
    }

    /**
     * Builds a REQUEST authorizer event in payload format version 2.0.
     * Uses the newer HTTP API-native shape with routeArn, routeKey, rawPath, and requestContext.http.
     */
    ObjectNode buildRequestAuthorizerEventV2(String httpMethod, String path, String routeKey,
                                          String apiId, String stageName, String region,
                                          HttpHeaders headers, UriInfo uriInfo,
                                          Map<String, String> stageVariables) {
        // rawPath is by contract the raw, unmodified path, so recover the trailing slash the
        // JAX-RS {proxy} binding stripped. routeArn keeps the normalized path for the same reason
        // methodArn does in the 1.0 shape above.
        String preservedPath = preserveTrailingSlash(path, rawRequestPath(uriInfo));

        ObjectNode event = objectMapper.createObjectNode();
        event.put("version", "2.0");
        event.put("type", "REQUEST");
        event.put("routeArn", buildMethodArn(region, apiId, stageName, httpMethod, path));
        event.put("routeKey", routeKey != null ? routeKey : "$default");
        event.put("rawPath", preservedPath);
        event.put("rawQueryString", uriInfo.getRequestUri().getRawQuery() != null
                ? uriInfo.getRequestUri().getRawQuery() : "");

        putV2CookiesHeadersAndQuery(event, headers.getRequestHeaders(), ResteasyRequests.queryParameters(uriInfo));

        event.putObject("pathParameters");
        putStageVariables(event, stageVariables);

        // Request context
        ObjectNode ctx = event.putObject("requestContext");
        String arnRegion = region != null ? region : regionResolver.getDefaultRegion();
        ctx.put("accountId", regionResolver.getAccountId());
        ctx.put("apiId", apiId);
        ctx.put("domainName", AwsEndpoints.executeApiHost(apiId, arnRegion));
        ctx.put("domainPrefix", apiId);
        ctx.put("requestId", UUID.randomUUID().toString());
        ctx.put("routeKey", routeKey != null ? routeKey : "$default");
        ctx.put("stage", stageName);
        ctx.put("time", GATEWAY_REQUEST_TIME.format(Instant.now().atZone(ZoneOffset.UTC)));
        ctx.put("timeEpoch", System.currentTimeMillis());

        ObjectNode http = ctx.putObject("http");
        http.put("method", httpMethod);
        http.put("path", preservedPath);
        http.put("protocol", "HTTP/1.1");
        http.put("sourceIp", routeContext.sourceIp());
        http.put("userAgent", headers.getHeaderString("User-Agent") != null
                ? headers.getHeaderString("User-Agent") : "");

        return event;
    }

    private static String httpApiAuthorizerIdentityValue(ObjectNode event, String source) {
        boolean formatTwo = "2.0".equals(JsonNodes.asText(event.path("version")));
        JsonNode value;
        if (source.startsWith("$request.header.")) {
            return findHeaderIgnoreCase(event.path("headers"), source.substring("$request.header.".length())).orElse(null);
        } else if (source.startsWith("$request.querystring.")) {
            value = event.path("queryStringParameters").path(source.substring("$request.querystring.".length()));
        } else if (source.startsWith("$stageVariables.")) {
            value = event.path("stageVariables").path(source.substring("$stageVariables.".length()));
        } else if (source.startsWith("$context.")) {
            String variable = source.substring("$context.".length());
            if ("path".equals(variable)) {
                JsonNode context = event.path("requestContext");
                String stage = JsonNodes.asText(context.path("stage"));
                String path = formatTwo ? JsonNodes.asText(context.path("http").path("path")) : JsonNodes.asText(context.path("path"));
                return ("$default".equals(stage) ? "" : "/" + stage) + path;
            }
            String field = "extendedRequestId".equals(variable) ? "requestId" : variable;
            if (formatTwo) {
                field = switch (variable) {
                    case "httpMethod" -> "http.method";
                    case "protocol" -> "http.protocol";
                    case "identity.sourceIp" -> "http.sourceIp";
                    case "identity.userAgent" -> "http.userAgent";
                    case "requestTime" -> "time";
                    case "requestTimeEpoch" -> "timeEpoch";
                    default -> field;
                };
            }
            value = event.at("/requestContext/" + field.replace('.', '/'));
        } else {
            return null;
        }
        return value.isValueNode() && !value.isNull() ? JsonNodes.asText(value) : null;
    }

    private String extractToken(Authorizer authorizer, HttpHeaders headers, UriInfo uriInfo) {
        List<String> sources = authorizer.getIdentitySource();
        if (sources == null || sources.isEmpty()) {
            // Default: Authorization header
            String raw = headers.getHeaderString("Authorization");
            return stripBearer(raw);
        }
        for (String source : sources) {
            if (source.startsWith("$request.header.")) {
                String headerName = source.substring("$request.header.".length());
                String value = headers.getHeaderString(headerName);
                if (value != null) return stripBearer(value);
            } else if (source.startsWith("$request.querystring.")) {
                String paramName = source.substring("$request.querystring.".length());
                String value = ResteasyRequests.queryParameters(uriInfo).getFirst(paramName);
                if (value != null) return stripBearer(value);
            }
        }
        return null;
    }

    private String stripBearer(String value) {
        if (value == null) return null;
        if (value.startsWith("Bearer ")) return value.substring(7);
        return value;
    }

    // `raw` carries every claim the token actually presented (as strings, since that's the shape
    // requestContext.authorizer.jwt.claims uses on real AWS - a Lambda reads e.g. "sub" out of it
    // the same way regardless of provider), so enforceJwtAuthorizer's caller can propagate the full
    // set into the outgoing Lambda event instead of only the fields needed for verification.
    // `scopes` is the token's own scope list (scp claim first, else scope) or null when it has
    // neither - kept separate from `raw` because scope matching needs the pre-rendered values.
    // Package-private (like buildV2ProxyEvent) so the wire-format rendering is unit-testable.
    // `audPresent` records whether the token carries an `aud` claim at all, separately from
    // `audiences`: an `aud` that is present but empty or malformed must not fall back to client_id.
    record JwtClaims(String iss, boolean audPresent, List<String> audiences, String clientId, long exp,
                     Map<String, String> raw, List<String> scopes) {}

    /**
     * Whether a token satisfies a JWT authorizer's configured audience list. Like real API
     * Gateway, the token's {@code aud} may be a single string or an array (RFC 7519 §4.1.3);
     * it matches when any configured audience is among the token's audiences. Auth0, for one,
     * issues an array {@code aud} (the API plus its {@code /userinfo} endpoint) whenever the
     * {@code openid} scope is requested. Cognito access tokens omit {@code aud} and carry
     * {@code client_id} instead, so {@code client_id} is checked only when {@code aud} is absent;
     * when both are present, API Gateway evaluates {@code aud} alone.
     */
    static boolean audienceMatches(List<String> configuredAudiences, JwtClaims claims) {
        if (claims.audPresent()) {
            return configuredAudiences.stream().anyMatch(claims.audiences()::contains);
        }
        return claims.clientId() != null && configuredAudiences.contains(claims.clientId());
    }

    /** The token's {@code aud} claim as a list: a string becomes one entry, an array keeps its strings. */
    private static List<String> parseAudiences(JsonNode aud) {
        if (aud.isString()) {
            return List.of(JsonNodes.asText(aud));
        }
        if (aud.isArray()) {
            List<String> audiences = new ArrayList<>();
            for (JsonNode item : aud) {
                if (item.isString()) {
                    audiences.add(JsonNodes.asText(item));
                }
            }
            return List.copyOf(audiences);
        }
        return List.of();
    }

    JwtClaims parseJwtClaims(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length < 2) return null;
            byte[] payloadBytes = Base64.getUrlDecoder().decode(padBase64(parts[1]));
            String payload = new String(payloadBytes, StandardCharsets.UTF_8);
            JsonNode claims = objectMapper.readTree(payload);
            String iss = JsonNodes.asText(claims.path("iss"), null);
            boolean audPresent = claims.hasNonNull("aud");
            List<String> audiences = parseAudiences(claims.path("aud"));
            // Cognito access tokens omit `aud` and use `client_id` instead. AWS HTTP API
            // JWT authorizers fall back to `client_id` only when `aud` is absent.
            String clientId = JsonNodes.asText(claims.path("client_id"), null);
            long exp = JsonNodes.asLong(claims.path("exp"), 0);

            // AWS's real requestContext.authorizer.jwt.claims flattens every claim to a string
            // - mirrored here rather than dropping or restructuring anything, since callers may
            // read any claim name, not just the ones this method itself validates. The exact
            // per-type rendering is renderClaimValue's (measured, not JSON for arrays/nulls).
            Map<String, String> raw = new LinkedHashMap<>();
            java.util.Iterator<Map.Entry<String, JsonNode>> fields = claims.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String rendered = renderClaimValue(field.getValue());
                if (rendered != null) raw.put(field.getKey(), rendered);
            }

            return new JwtClaims(iss, audPresent, audiences, clientId, exp, raw, deriveJwtScopes(claims));
        } catch (Exception e) {
            LOG.debugv("JWT parse error: {0}", e.getMessage());
            return null;
        }
    }

    /**
     * Renders a claim value the way API Gateway's payload 2.0 JWT authorizer context does
     * (measured against real HTTP APIs, 2026-08): strings as-is, numbers/booleans stringified,
     * arrays as a space-separated bracket form (e.g. {@code cognito:groups} →
     * {@code "[admin poweruser]"} - not JSON), null-valued claims omitted (returns null),
     * nested objects as JSON text as a fallback.
     */
    private static String renderClaimValue(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (value.isString()) return JsonNodes.asText(value);
        if (value.isArray()) {
            StringBuilder sb = new StringBuilder("[");
            for (JsonNode item : value) {
                if (sb.length() > 1) sb.append(' ');
                sb.append(item.isString() ? JsonNodes.asText(item) : item.toString());
            }
            return sb.append(']').toString();
        }
        return value.toString();
    }

    /**
     * Extracts the token's scope list from its payload: the {@code scp} claim (array, or
     * space-separated string) wins, else the {@code scope} claim (either form - the string
     * form is what Cognito access tokens use, e.g. {@code "read write"} → {@code [read, write]}).
     * Returns null when the token carries neither - the claim pair API Gateway evaluates
     * against a route's {@code authorizationScopes} and surfaces as {@code jwt.scopes}.
     */
    private static List<String> deriveJwtScopes(JsonNode claims) {
        for (String key : List.of("scp", "scope")) {
            JsonNode value = claims.get(key);
            if (value == null) continue;
            if (value.isArray() && !value.isEmpty()) {
                List<String> scopes = new java.util.ArrayList<>();
                value.forEach(item -> scopes.add(item.isString() ? JsonNodes.asText(item) : item.toString()));
                return List.copyOf(scopes);
            }
            if (value.isString() && !JsonNodes.asText(value).isBlank()) {
                return List.of(JsonNodes.asText(value).trim().split("\\s+"));
            }
        }
        return null;
    }

    private static String padBase64(String base64) {
        return switch (base64.length() % 4) {
            case 2 -> base64 + "==";
            case 3 -> base64 + "=";
            default -> base64;
        };
    }

    private static void putStageVariables(ObjectNode event, Map<String, String> stageVariables) {
        if (stageVariables == null || stageVariables.isEmpty()) {
            event.putNull("stageVariables");
            return;
        }
        ObjectNode variables = event.putObject("stageVariables");
        stageVariables.forEach(variables::put);
    }

    /** Reuses the REST v1 event shape, then applies the documented HTTP API v1 differences. */
    String buildV1ProxyEvent(String httpMethod, String path, String routeKey,
                             String apiId, String region, String stageName,
                             Map<String, String> stageVariables,
                             HttpHeaders headers, UriInfo uriInfo, byte[] body, String requestId,
                             Map<String, String> jwtClaims, List<String> jwtScopes,
                             ObjectNode lambdaAuthorizerContext,
                             ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity) {
        String[] routeParts = routeKey == null ? new String[0] : routeKey.split("\\s+", 2);
        String resourcePath = routeParts.length == 2 ? routeParts[1] : path;
        String json = buildProxyEvent(region, apiId, httpMethod, path, resourcePath, null,
                stageName, null, headers, uriInfo, body, requestId, null, null, null, iamIdentity);

        try {
            ObjectNode event = (ObjectNode) objectMapper.readTree(json);
            event.put("version", "1.0");
            putStageVariables(event, stageVariables);

            Map<String, List<String>> lowercaseHeaders = new LinkedHashMap<>();
            headers.getRequestHeaders().forEach((name, values) ->
                    lowercaseHeaders.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>())
                            .addAll(values));
            putSingleValueHeaders(event, lowercaseHeaders);
            putMultiValueHeaders(event, lowercaseHeaders);

            if (event.path("pathParameters").isEmpty()) {
                event.putNull("pathParameters");
            }

            ObjectNode context = (ObjectNode) event.path("requestContext");
            context.putNull("resourceId");
            // Payload 1.0 keeps claims and scopes directly under authorizer; jwt belongs to 2.0.
            if (jwtClaims != null) {
                ObjectNode authorizer = context.putObject("authorizer");
                ObjectNode claims = authorizer.putObject("claims");
                jwtClaims.forEach(claims::put);
                if (jwtScopes == null) {
                    authorizer.putNull("scopes");
                } else {
                    ArrayNode scopes = authorizer.putArray("scopes");
                    jwtScopes.forEach(scopes::add);
                }
            } else if (lambdaAuthorizerContext != null) {
                context.putObject("authorizer").set("lambda", lambdaAuthorizerContext);
            } else {
                ObjectNode authorizer = context.putObject("authorizer");
                authorizer.putNull("claims");
                authorizer.putNull("scopes");
            }

            if (body != null && body.length > 0) {
                boolean isText = isV2TextContentType(headers.getHeaderString(HttpHeaders.CONTENT_TYPE));
                event.put("body", isText
                        ? new String(body, StandardCharsets.UTF_8)
                        : Base64.getEncoder().encodeToString(body));
                event.put("isBase64Encoded", !isText);
            }
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize v1 proxy event", e);
        }
    }

    String buildV2ProxyEvent(String httpMethod, String path, String routeKey,
                                     String apiId, String region, String stageName,
                                     HttpHeaders headers, UriInfo uriInfo,
                                     byte[] body, String requestId) {
        return buildV2ProxyEvent(httpMethod, path, routeKey, apiId, region, stageName,
                headers, uriInfo, body, requestId, null, null);
    }

    // jwtClaims is non-null only when the route's authorizer is JWT-type and verification
    // succeeded (see dispatchV2/enforceJwtAuthorizer) - null means either no authorizer on this
    // route (Auth: NONE) or a CUSTOM/REQUEST authorizer. jwtScopes is non-null only when that
    // route additionally carries authorizationScopes (see JwtAuthorizerResult).
    String buildV2ProxyEvent(String httpMethod, String path, String routeKey,
                                     String apiId, String region, String stageName,
                                     HttpHeaders headers, UriInfo uriInfo,
                                     byte[] body, String requestId, Map<String, String> jwtClaims,
                                     List<String> jwtScopes) {
        return buildV2ProxyEvent(httpMethod, path, routeKey, apiId, region, stageName,
                headers, uriInfo, body, requestId, jwtClaims, jwtScopes, null);
    }

    // lambdaAuthorizerContext is what a CUSTOM/REQUEST authorizer returned (see
    // enforceRequestAuthorizerV2). It is mutually exclusive with jwtClaims: a route carries one
    // authorizer, not both.
    String buildV2ProxyEvent(String httpMethod, String path, String routeKey,
                                     String apiId, String region, String stageName,
                                     HttpHeaders headers, UriInfo uriInfo,
                                     byte[] body, String requestId, Map<String, String> jwtClaims,
                                     List<String> jwtScopes, ObjectNode lambdaAuthorizerContext) {
        return buildV2ProxyEvent(httpMethod, path, routeKey, apiId, region, stageName,
                headers, uriInfo, body, requestId, jwtClaims, jwtScopes, lambdaAuthorizerContext, null);
    }

    // iamIdentity is the verified SigV4 caller on an AWS_IAM route, and is mutually exclusive with
    // both jwtClaims and lambdaAuthorizerContext for the same reason they are with each other.
    String buildV2ProxyEvent(String httpMethod, String path, String routeKey,
                                     String apiId, String region, String stageName,
                                     HttpHeaders headers, UriInfo uriInfo,
                                     byte[] body, String requestId, Map<String, String> jwtClaims,
                                     List<String> jwtScopes, ObjectNode lambdaAuthorizerContext,
                                     ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity) {
        return buildV2ProxyEvent(httpMethod, path, routeKey, apiId, region, stageName,
                headers, uriInfo, body, requestId, jwtClaims, jwtScopes, lambdaAuthorizerContext,
                iamIdentity, null);
    }

    String buildV2ProxyEvent(String httpMethod, String path, String routeKey,
                                     String apiId, String region, String stageName,
                                     HttpHeaders headers, UriInfo uriInfo,
                                     byte[] body, String requestId, Map<String, String> jwtClaims,
                                     List<String> jwtScopes, ObjectNode lambdaAuthorizerContext,
                                     ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity,
                                     Map<String, String> stageVariables) {
        // The JAX-RS {proxy} binding strips a trailing slash, but rawPath is by contract the
        // raw path and routers treat /x and /x/ as distinct routes. Recover it from the raw
        // request URI for the event path fields. Route matching in dispatchV2 and the
        // pathParameters extraction below continue to use the normalized `path`, mirroring what
        // buildProxyEvent already does for REST (V1).
        String preservedPath = preserveTrailingSlash(path, rawRequestPath(uriInfo));


        ObjectNode event = objectMapper.createObjectNode();
        event.put("version", "2.0");
        event.put("routeKey", routeKey != null ? routeKey : "$default");
        event.put("rawPath", preservedPath);

        event.put("rawQueryString", uriInfo.getRequestUri().getRawQuery() != null
                ? uriInfo.getRequestUri().getRawQuery() : "");

        putV2CookiesHeadersAndQuery(event, headers.getRequestHeaders(), ResteasyRequests.queryParameters(uriInfo));

        Map<String, String> pathParams = extractV2PathParams(routeKey, path);
        if (!pathParams.isEmpty()) {
            ObjectNode pp = event.putObject("pathParameters");
            pathParams.forEach(pp::put);
        }

        if (stageVariables != null && !stageVariables.isEmpty()) {
            putStageVariables(event, stageVariables);
        }

        ObjectNode ctx = event.putObject("requestContext");
        ctx.put("accountId", regionResolver.getAccountId());
        ctx.put("apiId", apiId);
        ctx.put("domainName", AwsEndpoints.executeApiHost(apiId, region));
        ctx.put("domainPrefix", apiId);
        ctx.put("requestId", requestId);
        ctx.put("routeKey", routeKey != null ? routeKey : "$default");
        ctx.put("stage", stageName);
        ctx.put("time", GATEWAY_REQUEST_TIME.format(Instant.now().atZone(ZoneOffset.UTC)));
        ctx.put("timeEpoch", System.currentTimeMillis());

        ObjectNode http = ctx.putObject("http");
        http.put("method", httpMethod);
        http.put("path", preservedPath);
        http.put("protocol", "HTTP/1.1");
        http.put("sourceIp", routeContext.sourceIp());
        http.put("userAgent", headers.getHeaderString("User-Agent") != null
                ? headers.getHeaderString("User-Agent") : "");

        // Matches AWS's real HTTP API JWT authorizer shape: requestContext.authorizer.jwt.claims
        // retains the token's claims, while jwt.scopes is null unless the route carries
        // authorizationScopes - measured API Gateway (2026-08) renders "scopes": null on
        // unscoped routes even when the token has a scope claim, and the token's full scope
        // list (dispatch hands it over as jwtScopes) on scoped routes. This differs from the
        // v1/REST CUSTOM-authorizer shape (requestContext.authorizer.principalId/<claim>)
        // built elsewhere in this class. Previously enforceJwtAuthorizer's claims were
        // discarded instead of reaching here, so this node was never present at all.
        if (jwtClaims != null && !jwtClaims.isEmpty()) {
            ObjectNode authorizerNode = ctx.putObject("authorizer");
            ObjectNode jwtNode = authorizerNode.putObject("jwt");
            ObjectNode claimsNode = jwtNode.putObject("claims");
            jwtClaims.forEach(claimsNode::put);

            if (jwtScopes == null) {
                jwtNode.putNull("scopes");
            } else {
                ArrayNode scopesNode = jwtNode.putArray("scopes");
                jwtScopes.forEach(scopesNode::add);
            }
        } else if (lambdaAuthorizerContext != null) {
            // AWS delivers the context verbatim under requestContext.authorizer.lambda, nesting
            // included, unlike a REST API's flattened string map.
            //
            // Two omissions, both because the AWS behaviour could not be measured: principalId
            // is not surfaced here, and a context-less allow leaves the authorizer node absent
            // rather than rendering "lambda": null.
            ctx.putObject("authorizer").set("lambda", lambdaAuthorizerContext);
        } else if (iamIdentity != null) {
            // AWS's IAM-authorized HTTP API shape: requestContext.authorizer.iam. cognitoIdentity
            // and principalOrgId stay null - Floci models neither an identity pool federating into
            // execute-api nor Organizations membership. callerId and userId are the same principal
            // id AWS repeats across both fields for a long-term IAM user credential.
            ObjectNode iamNode = ctx.putObject("authorizer").putObject("iam");
            iamNode.put("accessKey", iamIdentity.accessKey());
            iamNode.put("accountId", iamIdentity.accountId());
            iamNode.put("callerId", iamIdentity.userId());
            iamNode.putNull("cognitoIdentity");
            iamNode.putNull("principalOrgId");
            iamNode.put("userArn", iamIdentity.userArn());
            iamNode.put("userId", iamIdentity.userId());
        }

        if (body != null && body.length > 0) {
            boolean isText = isV2TextContentType(headers.getHeaderString(HttpHeaders.CONTENT_TYPE));
            event.put("body", isText
                    ? new String(body, StandardCharsets.UTF_8)
                    : Base64.getEncoder().encodeToString(body));
            event.put("isBase64Encoded", !isText);
        } else {
            event.putNull("body");
            event.put("isBase64Encoded", false);
        }

        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize v2 proxy event", e);
        }
    }

    /**
     * Writes {@code cookies}, {@code headers} and {@code queryStringParameters} the way payload
     * format 2.0 carries them, for both the Lambda integration event and the Lambda authorizer
     * event. Format 2.0 has no multi-value maps: AWS combines duplicate headers and duplicate
     * query strings with commas, and lists the request's cookies in their own array, which is
     * left out when the request has none.
     */
    private static void putV2CookiesHeadersAndQuery(ObjectNode event,
                                                    MultivaluedMap<String, String> requestHeaders,
                                                    MultivaluedMap<String, String> queryParams) {
        List<String> cookies = CookieHeaders.cookiePairs(requestHeaders);
        if (!cookies.isEmpty()) {
            ArrayNode cookiesNode = event.putArray("cookies");
            cookies.forEach(cookiesNode::add);
        }

        ObjectNode headersNode = event.putObject("headers");
        for (Map.Entry<String, List<String>> e : requestHeaders.entrySet()) {
            if (!e.getValue().isEmpty()) {
                headersNode.put(e.getKey().toLowerCase(Locale.ROOT), String.join(",", e.getValue()));
            }
        }

        if (!queryParams.isEmpty()) {
            ObjectNode qsp = event.putObject("queryStringParameters");
            for (Map.Entry<String, List<String>> e : queryParams.entrySet()) {
                if (!e.getValue().isEmpty()) {
                    qsp.put(e.getKey(), String.join(",", e.getValue()));
                }
            }
        }
    }

    private static boolean isV2TextContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }

        try {
            MediaType mediaType = MediaType.valueOf(contentType);
            String type = (mediaType.getType() + "/" + mediaType.getSubtype()).toLowerCase(Locale.ROOT);
            if (mediaType.getParameters().isEmpty()) {
                return V2_TEXT_CONTENT_TYPES.contains(type);
            }
            return (MediaType.TEXT_PLAIN.equals(type) || MediaType.APPLICATION_JSON.equals(type))
                    && mediaType.getParameters().size() == 1
                    && StandardCharsets.UTF_8.name().equalsIgnoreCase(mediaType.getParameters().get("charset"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }


    // ──────────────────────────── Gateway responses ────────────────────────────

    private static final String GATEWAY_RESPONSE_HEADER_PREFIX = "gatewayresponse.header.";
    static final DateTimeFormatter GATEWAY_REQUEST_TIME =
            DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH);

    /**
     * The {@code {"message": ...}} answer a REST API gives when it, rather than the integration,
     * produces the response, shaped by the API's gateway response for {@code type}: the customised
     * type itself, else its DEFAULT_4XX / DEFAULT_5XX, else the plain body Floci always sent.
     */
    private Response gatewayResponse(GatewayResponseScope scope, GatewayResponseType type, int status,
                                     String message) {
        return gatewayResponse(scope, type, status, message, null);
    }

    private Response gatewayResponse(GatewayResponseScope scope, GatewayResponseType type, int status,
                                     String message, String validationError) {
        Response fallback = Response.status(status).entity(jsonMessage(message)).type(MediaType.APPLICATION_JSON)
                .build();
        return gatewayResponseOr(fallback, scope, type, message, validationError);
    }

    /**
     * The types whose gateway response sends only its own {@code x-amzn-ErrorType} when it maps one
     * (that exact key); the others send the mapped value ahead of theirs (measured on a REST API,
     * eu-west-1, 2026-10-26).
     */
    private static final Set<GatewayResponseType> MAPPED_ERROR_TYPE_REPLACES = EnumSet.of(
            GatewayResponseType.BAD_REQUEST_PARAMETERS, GatewayResponseType.BAD_REQUEST_BODY,
            GatewayResponseType.UNSUPPORTED_MEDIA_TYPE, GatewayResponseType.API_CONFIGURATION_ERROR,
            GatewayResponseType.INTEGRATION_FAILURE);

    /**
     * The {@code x-amzn-ErrorType} AWS sends with a gateway response of {@code type}, customised or
     * not (measured on a REST API, eu-west-1, 2026-10-26). Null for the types these sites never emit.
     */
    private static String gatewayErrorType(GatewayResponseType type) {
        return switch (type) {
            case INVALID_API_KEY -> "ForbiddenException";
            case UNAUTHORIZED -> "UnauthorizedException";
            case ACCESS_DENIED -> "AccessDeniedException";
            case AUTHORIZER_FAILURE, AUTHORIZER_CONFIGURATION_ERROR -> "AuthorizerConfigurationException";
            case BAD_REQUEST_PARAMETERS, BAD_REQUEST_BODY, UNSUPPORTED_MEDIA_TYPE -> "BadRequestException";
            case API_CONFIGURATION_ERROR, INTEGRATION_FAILURE -> "InternalServerErrorException";
            case THROTTLED -> "TooManyRequestsException";
            case QUOTA_EXCEEDED -> "LimitExceededException";
            default -> null;
        };
    }

    private Response.ResponseBuilder gatewayResponseBuilder(GatewayResponseScope scope, GatewayResponseType type,
                                                            int status, String message, String validationError) {
        GatewayResponse configured = apiGatewayService.resolveGatewayResponse(scope.region(), scope.apiId(),
                type, status);
        if (configured == null) {
            return Response.status(status).entity(jsonMessage(message)).type(MediaType.APPLICATION_JSON);
        }
        return renderGatewayResponse(scope, configured, type, status, message, validationError);
    }

    /**
     * The {@code fallback} answer stays as it was (a {@code {"message"}} body, a bare status, or the
     * Lambda payload passed through) unless the API customised a gateway response for it.
     */
    private Response gatewayResponseOr(Response fallback, GatewayResponseScope scope, GatewayResponseType type,
                                       String message, String validationError) {
        GatewayResponse configured = apiGatewayService.resolveGatewayResponse(scope.region(), scope.apiId(),
                type, fallback.getStatus());
        Response.ResponseBuilder builder = configured == null ? Response.fromResponse(fallback)
                : renderGatewayResponse(scope, configured, type, fallback.getStatus(), message, validationError);
        if (configured != null && MAPPED_ERROR_TYPE_REPLACES.contains(type)
                && configured.getResponseParameters().containsKey(GATEWAY_RESPONSE_HEADER_PREFIX + "x-amzn-ErrorType")) {
            return builder.build();
        }
        return builder.header("x-amzn-ErrorType", gatewayErrorType(type)).build();
    }

    private Response.ResponseBuilder renderGatewayResponse(GatewayResponseScope scope, GatewayResponse configured,
                                                           GatewayResponseType type, int status, String message,
                                                           String validationError) {
        int finalStatus = status;
        if (configured.getStatusCode() != null) {
            try {
                finalStatus = Integer.parseInt(configured.getStatusCode());
            } catch (NumberFormatException e) {
                LOG.warnv("Gateway response {0} of API {1} carries a non-numeric statusCode {2}; keeping {3}",
                        configured.getResponseType(), scope.apiId(), configured.getStatusCode(), status);
            }
        }

        Map<String, String> headerMap = gatewayRequestHeaders(scope.headers());
        Map<String, String> queryMap = gatewayRequestQuery(scope.uriInfo());
        Map<String, String> pathMap = gatewayRequestPathParams(scope);
        Map<String, Object> context = gatewayResponseContext(scope, type, finalStatus, message, validationError);

        String contentType = MediaType.APPLICATION_JSON;
        String body = jsonMessage(message);
        Map<String, String> templates = configured.getResponseTemplates();
        if (!templates.isEmpty()) {
            String selected = selectGatewayResponseTemplate(templates, scope.headers());
            contentType = responseContentType(selected);
            VtlTemplateEngine.VtlContext vtlCtx = new VtlTemplateEngine.VtlContext(
                    scope.body() != null && scope.body().length > 0
                            ? new String(scope.body(), StandardCharsets.UTF_8) : null,
                    headerMap, queryMap, pathMap, scope.stageName(), scope.httpMethod(),
                    scope.resource() != null ? scope.resource().getPath() : null,
                    String.valueOf(context.get("requestId")), regionResolver.getAccountId(),
                    scope.stage() != null ? scope.stage().getVariables() : null, null, context);
            try {
                body = vtlEngine.evaluate(templates.get(selected), vtlCtx).body();
            } catch (RuntimeException e) {
                LOG.warnv("Gateway response {0} of API {1}: template for {2} failed to render ({3}); "
                        + "answering with the default body", configured.getResponseType(), scope.apiId(),
                        selected, e.getMessage());
            }
        }

        Response.ResponseBuilder rb = Response.status(finalStatus);
        for (Map.Entry<String, String> parameter : configured.getResponseParameters().entrySet()) {
            if (!parameter.getKey().startsWith(GATEWAY_RESPONSE_HEADER_PREFIX)) {
                continue;
            }
            String headerName = parameter.getKey().substring(GATEWAY_RESPONSE_HEADER_PREFIX.length());
            String headerValue = resolveGatewayResponseParameter(parameter.getValue(), scope, context,
                    headerMap, queryMap, pathMap);
            if (headerValue == null) {
                continue;
            }
            if (HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(headerName)) {
                contentType = responseContentType(headerValue, contentType);
            } else {
                rb.header(headerName, headerValue);
            }
        }
        return rb.entity(body).type(contentType);
    }

    /**
     * AWS picks the template whose content type the request's {@code Accept} header names, and
     * falls back to {@code application/json}, then to the first template declared.
     */
    private static String selectGatewayResponseTemplate(Map<String, String> templates, HttpHeaders headers) {
        String accept = headers != null ? headers.getHeaderString(HttpHeaders.ACCEPT) : null;
        if (accept != null) {
            for (String candidate : accept.split(",")) {
                String mediaType = candidate.contains(";")
                        ? candidate.substring(0, candidate.indexOf(';')).trim()
                        : candidate.trim();
                if (templates.containsKey(mediaType)) {
                    return mediaType;
                }
            }
        }
        if (templates.containsKey(MediaType.APPLICATION_JSON)) {
            return MediaType.APPLICATION_JSON;
        }
        return templates.keySet().iterator().next();
    }

    private String resolveGatewayResponseParameter(String source, GatewayResponseScope scope,
                                                   Map<String, Object> context, Map<String, String> headerMap,
                                                   Map<String, String> queryMap, Map<String, String> pathMap) {
        if (source == null) {
            return null;
        }
        if (source.length() >= 2 && source.startsWith("'") && source.endsWith("'")) {
            return source.substring(1, source.length() - 1);
        }
        if (source.startsWith("method.request.header.")) {
            return headerMap.get(source.substring("method.request.header.".length()));
        }
        if (source.startsWith("method.request.multivalueheader.")) {
            return joinedValues(scope.headers() != null ? scope.headers().getRequestHeaders() : null,
                    source.substring("method.request.multivalueheader.".length()));
        }
        if (source.startsWith("method.request.querystring.")) {
            return queryMap.get(source.substring("method.request.querystring.".length()));
        }
        if (source.startsWith("method.request.multivaluequerystring.")) {
            return joinedValues(scope.uriInfo() != null ? ResteasyRequests.queryParameters(scope.uriInfo()) : null,
                    source.substring("method.request.multivaluequerystring.".length()));
        }
        if (source.startsWith("method.request.path.")) {
            return pathMap.get(source.substring("method.request.path.".length()));
        }
        if (source.startsWith("context.")) {
            Object value = contextValue(context, source.substring("context.".length()));
            return value != null ? String.valueOf(value) : null;
        }
        if (source.startsWith("stageVariables.")) {
            Map<String, String> variables = scope.stage() != null ? scope.stage().getVariables() : null;
            return variables != null ? variables.get(source.substring("stageVariables.".length())) : null;
        }
        return null;
    }

    private static String joinedValues(MultivaluedMap<String, String> values, String name) {
        if (values == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : values.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name) && entry.getValue() != null && !entry.getValue().isEmpty()) {
                return String.join(",", entry.getValue());
            }
        }
        return null;
    }

    private static Object contextValue(Map<String, Object> context, String dottedPath) {
        Object current = context;
        for (String segment : dottedPath.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(segment);
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    /**
     * The {@code $context} a gateway response sees: the same request fields the proxy event
     * carries, plus {@code error} with the message, its JSON-quoted form, the response type and the
     * validator's detail, as AWS documents them.
     */
    private Map<String, Object> gatewayResponseContext(GatewayResponseScope scope, GatewayResponseType type,
                                                       int status, String message, String validationError) {
        Map<String, Object> context = restRequestContext(scope, routeContext.requestId(scope.headers()));
        context.put("status", status);

        String messageString;
        try {
            messageString = objectMapper.writeValueAsString(message);
        } catch (JacksonException e) {
            messageString = "null";
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("messageString", messageString);
        error.put("responseType", type.name());
        error.put("validationErrorString", validationError != null ? validationError : "");
        context.put("error", error);
        return context;
    }

    private static Map<String, String> gatewayRequestHeaders(HttpHeaders headers) {
        Map<String, String> headerMap = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (headers == null || headers.getRequestHeaders() == null) {
            return headerMap;
        }
        for (Map.Entry<String, List<String>> entry : headers.getRequestHeaders().entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                headerMap.put(entry.getKey(), entry.getValue().get(entry.getValue().size() - 1));
            }
        }
        return headerMap;
    }

    private static Map<String, String> gatewayRequestQuery(UriInfo uriInfo) {
        Map<String, String> queryMap = new HashMap<>();
        if (uriInfo == null || ResteasyRequests.queryParameters(uriInfo) == null) {
            return queryMap;
        }
        for (Map.Entry<String, List<String>> entry : ResteasyRequests.queryParameters(uriInfo).entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                queryMap.put(entry.getKey(), entry.getValue().get(0));
            }
        }
        return queryMap;
    }

    private Map<String, String> gatewayRequestPathParams(GatewayResponseScope scope) {
        if (scope.resource() == null || scope.resource().getPath() == null) {
            return new HashMap<>();
        }
        return requestPathParams(scope.resource().getPath(), scope.path());
    }

    private String jsonMessage(String message) {
        return objectMapper.createObjectNode().put("message", message).toString();
    }

    /** Writes an explicit JSON null rather than omitting the field, which is what AWS sends. */
    private static void putOrNull(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    // ──────────────────────────── Path matching ────────────────────────────

    /**
     * The request path a private integration sends to its backend, as the caller encoded it. API Gateway keeps
     * the stage segment in it, except for {@code $default}, which has none.
     */
    static String rawTargetPath(String normalizedPath, String rawRequestPath, String stageName) {
        boolean defaultStage = DEFAULT_STAGE.equals(stageName);
        if (rawRequestPath != null) {
            int start = 0;
            int segments = EXECUTE_API_PREFIX_SEGMENTS + (defaultStage ? 1 : 0);
            for (int segment = 0; segment < segments && start >= 0; segment++) {
                start = rawRequestPath.indexOf('/', start + 1);
            }
            if (start >= 0) {
                return rawRequestPath.substring(start);
            }
            if (defaultStage && rawRequestPath.startsWith("/execute-api/")) {
                return "/";
            }
        }
        String path = preserveTrailingSlash(normalizedPath, rawRequestPath);
        return defaultStage ? path : "/" + stageName + path;
    }

    String rawRequestPath(UriInfo uriInfo) {
        String rewrittenPath = routeContext.rewrittenRequestPath();
        return rewrittenPath != null ? rewrittenPath : uriInfo.getRequestUri().getRawPath();
    }

    private String restoreGreedyPathValue(String routed, String rawValue) {
        String received = routeContext.receivedPath();
        if (routed == null || received == null || !received.contains("//")) {
            return rawValue;
        }

        // The received path must match the routed suffix once RESTEasy's slash collapsing is applied.
        // Use the already extracted value to locate its boundary, including the separator before it.
        String collapsed = received.replaceAll("/{2,}", "/");
        if (!routed.endsWith(collapsed)) {
            return rawValue;
        }
        String suffix = "/" + rawValue;
        int end = collapsed.length();
        if (!collapsed.endsWith(suffix)) {
            if (!collapsed.endsWith(suffix + "/")) {
                return rawValue;
            }
            end--;  // The routed capture omitted the trailing slash.
        }

        int boundary = receivedPathOffset(received, end - suffix.length());
        return received.substring(boundary + 1, receivedPathOffset(received, end));
    }

    private static int receivedPathOffset(String received, int collapsedOffset) {
        int offset = 0;
        for (int i = 0; i < collapsedOffset; i++) {
            if (received.charAt(offset++) == '/') {
                while (offset < received.length() && received.charAt(offset) == '/') {
                    offset++;
                }
            }
        }
        return offset;
    }

    private String proxyTargetPath(String normalizedPath, UriInfo uriInfo, String stageName) {
        return rawTargetPath(normalizedPath, rawRequestPath(uriInfo), stageName);
    }

    /**
     * The request path after the stage, as the caller encoded it, for reading path parameters off.
     * A trailing slash goes only when {@code normalizedPath} lost it too, so the segments line up with
     * the path the route was matched on. Null for a raw path in no known execute-api URL form, whose
     * parameters are then encoded from their decoded values.
     */
    static String rawStagelessPath(String normalizedPath, String rawRequestPath) {
        if (rawRequestPath == null) {
            return null;
        }
        int prefixSegments;
        if (rawRequestPath.startsWith("/execute-api/")) {
            prefixSegments = 3;
        } else if (rawRequestPath.startsWith("/_aws/execute-api/") || rawRequestPath.startsWith("/restapis/")) {
            prefixSegments = 4;
        } else {
            return null;
        }
        int start = 0;
        for (int segment = 0; segment < prefixSegments && start >= 0; segment++) {
            start = rawRequestPath.indexOf('/', start + 1);
        }
        String stageless = start >= 0 ? rawRequestPath.substring(start) : "/";
        boolean slashLost = stageless.length() > 1 && stageless.endsWith("/") && !normalizedPath.endsWith("/");
        return slashLost ? stageless.substring(0, stageless.length() - 1) : stageless;
    }

    /**
     * Re-appends a trailing slash that the JAX-RS {@code {proxy}} path-param binding strips.
     * A trailing slash is significant in the proxy event path (many routers treat {@code /x}
     * and {@code /x/} as distinct routes), so it is recovered from the raw request URI. The
     * normalized path is still used for resource matching and path-parameter extraction, which
     * mirrors AWS routing {@code /x/} to the {@code /x} resource while keeping the slash in the
     * delivered event. Returns {@code normalizedPath} unchanged for the root path or when the
     * raw request had no trailing slash.
     */
    static String preserveTrailingSlash(String normalizedPath, String rawRequestPath) {
        if (!"/".equals(normalizedPath) && !normalizedPath.endsWith("/")
                && rawRequestPath != null && rawRequestPath.endsWith("/")) {
            return normalizedPath + "/";
        }
        return normalizedPath;
    }

    /**
     * Finds all matching resources for {@code requestPath}, most specific first.
     *
     * <p>Ranked as measured on AWS, with exact, parameterised and greedy resources in one list:
     * more literal segments first, then more segments before any greedy parameter, then the
     * resource whose literal sits further left at the first position where the two differ. So
     * {@code /s/b/{proxy+}} beats {@code /s/{x}/{y}} for {@code /s/b/c}, and
     * {@code /a/{x}/c/{z+}} beats {@code /a/b/{proxy+}} for {@code /a/b/c/d}.
     */
    List<ApiGatewayResource> matchResources(List<ApiGatewayResource> resources, String requestPath) {
        String[] rParts = requestPath.split("/", -1);
        List<ApiGatewayResource> matches = new ArrayList<>();
        for (ApiGatewayResource r : resources) {
            if (r.getPath() != null && pathMatches(r.getPath(), rParts)) {
                matches.add(r);
            }
        }
        matches.sort(ApiGatewayExecuteController::compareSpecificity);
        return matches;
    }

    /**
     * Finds the best-matching resource for {@code requestPath}, the first of {@link #matchResources}.
     */
    ApiGatewayResource matchResource(List<ApiGatewayResource> resources, String requestPath) {
        List<ApiGatewayResource> matches = matchResources(resources, requestPath);
        return matches.isEmpty() ? null : matches.get(0);
    }

    /**
     * True when every segment before any greedy parameter matches: a literal matches itself, a
     * {@code {param}} any one segment. A greedy resource then needs a non-empty remainder, the root
     * {@code /{proxy+}} too: AWS answers {@code /} from the root resource's own methods only, and with
     * none refuses it as {@code Missing Authentication Token} (measured, us-east-1). Any other resource
     * needs no more segments.
     */
    private static boolean pathMatches(String resourcePath, String[] rParts) {
        String[] fixed = fixedSegments(resourcePath);
        boolean greedy = greedyParentPrefix(resourcePath) != null;
        if (greedy ? rParts.length < fixed.length : rParts.length != fixed.length) {
            return false;
        }
        for (int i = 0; i < fixed.length; i++) {
            if (!ResourcePaths.isPathParameter(fixed[i]) && !fixed[i].equals(rParts[i])) {
                return false;
            }
        }
        return !greedy || !String.join("/", Arrays.copyOfRange(rParts, fixed.length, rParts.length)).isEmpty();
    }

    /**
     * True when the path as the caller encoded it, split only at the slashes it sent, matches
     * {@code resourcePath} too ({@link #pathMatches}), each segment compared decoded. An encoded slash
     * before a literal segment moves that literal out of place.
     */
    private static boolean receivedPathMatches(String resourcePath, String rawPath) {
        String[] segments = Arrays.stream(rawPath.split("/", -1))
                .map(PathTemplateResolver::decodePathValue)
                .toArray(String[]::new);
        return pathMatches(resourcePath, segments);
    }

    private static int compareSpecificity(ApiGatewayResource a, ApiGatewayResource b) {
        String[] fa = fixedSegments(a.getPath());
        String[] fb = fixedSegments(b.getPath());
        int order = Long.compare(literalCount(fb), literalCount(fa));
        if (order == 0) {
            order = Integer.compare(fb.length, fa.length);
        }
        for (int i = 0; order == 0 && i < fa.length; i++) {
            order = Boolean.compare(ResourcePaths.isPathParameter(fa[i]), ResourcePaths.isPathParameter(fb[i]));
        }
        return order;
    }

    /** The segments of {@code resourcePath} before its greedy parameter, or all of them. */
    private static String[] fixedSegments(String resourcePath) {
        String[] parts = resourcePath.split("/", -1);
        return greedyParentPrefix(resourcePath) == null ? parts : Arrays.copyOf(parts, parts.length - 1);
    }

    private static long literalCount(String[] segments) {
        return Arrays.stream(segments).filter(s -> !ResourcePaths.isPathParameter(s)).count();
    }

    /**
     * Returns the literal prefix preceding a resource's greedy segment, or {@code null} when the
     * resource declares none. {@code /assets/{rest+}} yields {@code /assets/}, and the root greedy
     * resource {@code /{proxy+}} yields {@code /}.
     *
     * <p>Only a <em>terminal</em> greedy segment counts, matching AWS, where a greedy parameter is
     * allowed solely as the last segment of a resource path and captures every descendant below
     * the parent. This is what lets routing treat {@code /assets/{rest+}} as greedy: keying on the
     * literal {@code {proxy+}} left such a resource to the single-segment template matcher, which
     * compares segment counts, so {@code /assets/foo} matched but {@code /assets/img/logo.png}
     * matched nothing at all.
     */
    private static String greedyParentPrefix(String resourcePath) {
        if (resourcePath == null) return null;
        int lastSlash = resourcePath.lastIndexOf('/');
        if (lastSlash < 0) return null;
        if (!ResourcePaths.isGreedySegment(resourcePath.substring(lastSlash + 1))) return null;
        return resourcePath.substring(0, lastSlash + 1);
    }

    /**
     * Returns the greedy path parameter for a matched resource, or an empty map when the resource
     * declares none. It is the companion to {@link #extractPathParams}, which skips it deliberately.
     *
     * <p>AWS emits it solely for a greedy resource such as {@code /files/{proxy+}}, and its value
     * is the remainder after the literal prefix: {@code a/b/c} for {@code /files/a/b/c}, not the
     * whole request path. A plain parameterised resource such as {@code /datasets/{datasetId}}
     * receives no extra key, so integrations validating the event against a strict schema
     * (JSON Schema {@code additionalProperties: false}) do not see an undeclared property.
     *
     * <p>The parameter is named by the template, since {@code {proxy+}} is only the conventional
     * spelling, so the name is read from the resource rather than hardcoded.
     */
    private static Map<String, String> greedyPathParam(String resourcePath, String requestPath) {
        if (requestPath == null || greedyParentPrefix(resourcePath) == null) return Map.of();

        String[] tParts = resourcePath.split("/", -1);
        int greedyIndex = tParts.length - 1;   // terminal by definition of greedyParentPrefix
        String greedy = tParts[greedyIndex];
        String name = greedy.substring(1, greedy.length() - 2);

        String[] rParts = requestPath.split("/", -1);
        if (rParts.length <= greedyIndex) return Map.of();

        String remainder = String.join("/", Arrays.copyOfRange(rParts, greedyIndex, rParts.length));
        return remainder.isEmpty() ? Map.of() : Map.of(name, remainder);
    }

    /** A request's path parameters, decoded and as the caller encoded them, for an HTTP integration to forward. */
    private record ForwardedPathParams(Map<String, String> decoded, Map<String, String> raw) { }

    /**
     * The path parameters an {@code HTTP} or {@code HTTP_PROXY} integration forwards: the resource's
     * variables and its greedy one ({@link #requestPathParams}), each also as the caller encoded it,
     * so an encoded slash in a greedy value reaches the backend as sent.
     */
    private ForwardedPathParams forwardedPathParams(ApiGatewayResource resource, String path, UriInfo uriInfo) {
        Map<String, String> pathMap = requestPathParams(resource.getPath(), path);
        String routedPath = rawRequestPath(uriInfo);
        String rawPath = rawStagelessPath(path, routedPath);
        Map<String, String> rawPathMap = new LinkedHashMap<>(extractPathParams(resource.getPath(), rawPath));
        Map<String, String> rawGreedyParams = greedyPathParam(resource.getPath(), rawPath);
        rawPathMap.putAll(rawGreedyParams);
        rawGreedyParams.forEach((name, rawValue) -> {
            String receivedValue = restoreGreedyPathValue(routedPath, rawValue);
            if (receivedValue.equals(rawValue)
                    || !PathTemplateResolver.pathValueDecodesTo(rawValue, pathMap.get(name))) {
                return;
            }
            String decodedReceivedValue = PathTemplateResolver.decodePathValue(receivedValue);
            if (decodedReceivedValue != null) {
                pathMap.put(name, decodedReceivedValue);
                rawPathMap.put(name, receivedValue);
            }
        });
        return new ForwardedPathParams(pathMap, rawPathMap);
    }

    /**
     * A request's path parameters as the resource {@code resourcePath} names them, in a map the caller may change:
     * each {@code {name}} variable ({@link #extractPathParams}) and then a greedy resource's own variable
     * ({@link #greedyPathParam}).
     */
    private Map<String, String> requestPathParams(String resourcePath, String requestPath) {
        Map<String, String> params = new LinkedHashMap<>(extractPathParams(resourcePath, requestPath));
        params.putAll(greedyPathParam(resourcePath, requestPath));
        return params;
    }

    /**
     * Extracts named path parameters from a matched template path.
     * Given template {@code /items/{id}} and request {@code /items/item-1}, returns {@code {id=item-1}}.
     * A greedy template such as {@code /catalog/{kind}/{name+}} also yields the parameters before
     * its greedy one from a longer request: {@code {kind=scopes}} for {@code /catalog/scopes/a/b}.
     */
    private Map<String, String> extractPathParams(String templatePath, String requestPath) {
        Map<String, String> params = new HashMap<>();
        if (templatePath == null || requestPath == null) return params;
        String[] tParts = templatePath.split("/", -1);
        String[] rParts = requestPath.split("/", -1);
        boolean greedy = greedyParentPrefix(templatePath) != null;
        if (greedy ? rParts.length < tParts.length : tParts.length != rParts.length) return params;
        for (int i = 0; i < tParts.length; i++) {
            String t = tParts[i];
            if (ResourcePaths.isPathParameter(t)) {
                String name = t.substring(1, t.length() - 1);
                if (!name.endsWith("+")) { // skip {proxy+}
                    params.put(name, rParts[i]);
                }
            }
        }
        return params;
    }
}

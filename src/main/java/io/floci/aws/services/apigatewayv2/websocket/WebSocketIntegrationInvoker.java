package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.HttpRelay;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.IntegrationCaller;
import io.floci.aws.services.apigateway.StageVariables;
import io.floci.aws.services.apigateway.VtlTemplateEngine;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.proxy.ContextValueResolver;
import io.floci.aws.services.apigatewayv2.proxy.PinnedHttpClient;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * Resolves and invokes integration targets for WebSocket routes.
 * Supports AWS_PROXY (Lambda), AWS (Lambda, or an AWS service action such as {@code sns:action/Publish}, with VTL
 * templates), HTTP_PROXY, HTTP (with VTL templates), and MOCK integration types.
 */
@ApplicationScoped
public class WebSocketIntegrationInvoker {

    private static final Logger LOG = Logger.getLogger(WebSocketIntegrationInvoker.class);

    /**
     * Regex pattern matching ${stageVariables.variableName} references in URIs.
     */
    private static final String APPLICATION_JSON = "application/json";
    private static final String FORM_URLENCODED = "application/x-www-form-urlencoded";
    private static final String CONTENT_TYPE_HEADER = "Content-Type";
    private static final String HTTP_SCHEME = "http";
    private static final String HEADER_MAPPING_PREFIX = "integration.request.header.";
    private static final String CONTEXT_SOURCE_PREFIX = "context.";
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(10);

    private static final Set<String> REQUEST_EXCLUDED_HEADERS = Set.of(
            "host", "content-length", "expect", "trailers",
            "sec-websocket-key", "sec-websocket-version", "sec-websocket-extensions");

    private static final Set<String> UPGRADE_RESPONSE_EXCLUDED_HEADERS = Set.of(
            "content-length", "trailers",
            "sec-websocket-accept", "sec-websocket-key", "sec-websocket-version");

    private final LambdaService lambdaService;
    private final AwsServiceRouter serviceRouter;
    private final ObjectMapper objectMapper;
    private final VtlTemplateEngine vtlEngine;
    private final HttpClient httpClient;
    private final AddressResolver addressResolver;
    private final ApiGatewayIntegrationAuthorizer integrationAuthorizer;
    private final RegionResolver regionResolver;
    private final ContextValueResolver valueResolver;

    @Inject
    public WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                       ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                       EmulatorConfig config, ApiGatewayIntegrationAuthorizer integrationAuthorizer,
                                       RegionResolver regionResolver) {
        this(lambdaService, serviceRouter, objectMapper, vtlEngine, InetAddress::getAllByName,
                ContainerCaBundle.sslContext(config).orElse(null), integrationAuthorizer, regionResolver);
    }

    public WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                       ObjectMapper objectMapper, VtlTemplateEngine vtlEngine) {
        this(lambdaService, serviceRouter, objectMapper, vtlEngine, InetAddress::getAllByName);
    }

    WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                AddressResolver addressResolver) {
        this(lambdaService, serviceRouter, objectMapper, vtlEngine, addressResolver, null, null, null);
    }

    private WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                        ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                        AddressResolver addressResolver, SSLContext sslContext,
                                        ApiGatewayIntegrationAuthorizer integrationAuthorizer, RegionResolver regionResolver) {
        this.lambdaService = lambdaService;
        this.serviceRouter = serviceRouter;
        this.objectMapper = objectMapper;
        this.vtlEngine = vtlEngine;
        this.httpClient = ContainerCaBundle.httpClientBuilder(sslContext).build();
        this.addressResolver = addressResolver;
        this.integrationAuthorizer = integrationAuthorizer;
        this.regionResolver = regionResolver;
        this.valueResolver = new ContextValueResolver(objectMapper);
    }

    @FunctionalInterface
    interface AddressResolver {
        InetAddress[] resolve(String host) throws IOException;
    }

    private record HttpBackendResponse(int statusCode, String body, Map<String, List<String>> headers) {
    }

    @PreDestroy
    void shutdown() {
        // HttpClient does not have an explicit close in Java 11-20.
        // In Java 21+ HttpClient implements AutoCloseable. For forward compatibility,
        // we attempt to close if the method is available.
        try {
            httpClient.close();
        } catch (UnsupportedOperationException | NoSuchMethodError e) {
            // Pre-Java 21 — no-op, GC will handle cleanup
        }
    }

    /**
     * Result of an integration invocation.
     *
     * @param statusCode    HTTP-like status code from the integration response
     * @param body          response body (may be null)
     * @param functionError function error string if the Lambda reported an error (may be null)
     * @param headers       response headers from the integration (may be null)
     */
    public record IntegrationResult(int statusCode, String body, String functionError,
                                    Map<String, List<String>> headers) {
        /** Convenience constructor without headers (backwards compatible). */
        public IntegrationResult(int statusCode, String body, String functionError) {
            this(statusCode, body, functionError, null);
        }
    }

    /**
     * Invoke the integration for a route.
     *
     * @param region            the AWS region
     * @param integration       the Integration model
     * @param routeKey          the key of the matched route, which the event does not carry for {@code $default}
     * @param eventJson         the serialized proxy event JSON
     * @param stageVariables    stage variables for URI substitution
     * @param requestTemplates  request templates (for MOCK integration)
     * @param responseTemplates response templates (for MOCK integration)
     * @return the integration result
     */
    public IntegrationResult invoke(String region, Integration integration, String routeKey, String eventJson,
                                    Map<String, String> stageVariables,
                                    Map<String, String> requestTemplates,
                                    Map<String, String> responseTemplates) {
        String integrationType = integration.getIntegrationType();
        if (integrationType == null) {
            integrationType = "AWS_PROXY";
        }

        return switch (integrationType) {
            case "AWS_PROXY" -> invokeAwsProxy(region, integration, routeKey, eventJson, stageVariables);
            case "AWS" -> invokeAws(region, integration, routeKey, eventJson, stageVariables, requestTemplates,
                    responseTemplates);
            case "HTTP_PROXY" -> invokeHttpProxy(integration, eventJson, stageVariables);
            case "HTTP" -> invokeHttp(integration, eventJson, stageVariables, requestTemplates, responseTemplates);
            case "MOCK" -> invokeMock(integration, stageVariables, requestTemplates, responseTemplates);
            default -> {
                LOG.debugv("Unsupported integration type: {0}", integrationType);
                yield new IntegrationResult(500, null, "Unsupported integration type: " + integrationType);
            }
        };
    }

    /**
     * Invoke a Lambda function via AWS_PROXY integration.
     */
    private IntegrationResult invokeAwsProxy(String region, Integration integration, String routeKey,
                                             String eventJson, Map<String, String> stageVariables) {
        String uri = integration.getIntegrationUri();
        uri = substituteStageVariables(uri, stageVariables);

        String functionName = extractFunctionName(uri);
        if (functionName == null || functionName.isEmpty()) {
            LOG.debugv("Could not extract function name from integration URI: {0}", uri);
            return new IntegrationResult(500, null, "No Lambda function in integration URI: " + uri);
        }

        requireLambdaAccess(integration, region, routeKey, eventJson, stageVariables, functionName);

        LOG.debugv("Invoking Lambda function {0} for AWS_PROXY integration", functionName);

        InvokeResult result = lambdaService.invokeTarget(region, functionName,
                eventJson.getBytes(StandardCharsets.UTF_8), InvocationType.RequestResponse);

        int statusCode = 200;
        String body = null;
        String functionError = result.getFunctionError();
        Map<String, List<String>> responseHeaders = null;

        byte[] payload = result.getPayload();
        if (payload != null && payload.length > 0) {
            String payloadStr = new String(payload, StandardCharsets.UTF_8);
            try {
                JsonNode responseNode = objectMapper.readTree(payloadStr);
                if (responseNode.has("statusCode")) {
                    statusCode = JsonNodes.asInt(responseNode.get("statusCode"), 200);
                }
                if (responseNode.has("body")) {
                    body = JsonNodes.asText(responseNode.get("body"));
                }
                // Extract response headers (used by $connect to propagate to upgrade response)
                if (responseNode.has("headers") && responseNode.get("headers").isObject()) {
                    responseHeaders = new HashMap<>();
                    JsonNode headersNode = responseNode.get("headers");
                    Iterator<Map.Entry<String, JsonNode>> fields = headersNode.properties().iterator();
                    while (fields.hasNext()) {
                        Map.Entry<String, JsonNode> field = fields.next();
                        responseHeaders.put(field.getKey(), List.of(JsonNodes.asText(field.getValue())));
                    }
                }
            } catch (Exception e) {
                LOG.debugv("Failed to parse Lambda response as JSON: {0}", e.getMessage());
                body = payloadStr;
            }
        }

        return new IntegrationResult(statusCode, body, functionError, responseHeaders);
    }

    /**
     * Invoke an AWS integration with VTL template transformation: a Lambda function, named by its ARN or by an
     * {@code arn:aws:apigateway:{region}:lambda:path/...} URI, or the service action another service's
     * {@code action/} or {@code path/} URI names ({@link #invokeService}).
     * Applies requestTemplates before invocation and responseTemplates after.
     * Uses templates from the method parameters first, falling back to the integration model's templates.
     */
    private IntegrationResult invokeAws(String region, Integration integration, String routeKey, String eventJson,
                                        Map<String, String> stageVariables,
                                        Map<String, String> requestTemplates,
                                        Map<String, String> responseTemplates) {
        String uri = integration.getIntegrationUri();
        uri = substituteStageVariables(uri, stageVariables);

        // Use passed templates, falling back to integration model's templates
        Map<String, String> effectiveRequestTemplates = (requestTemplates != null && !requestTemplates.isEmpty())
                ? requestTemplates
                : integration.getRequestTemplates();
        Map<String, String> effectiveResponseTemplates = (responseTemplates != null && !responseTemplates.isEmpty())
                ? responseTemplates
                : integration.getResponseTemplates();

        AwsServiceRouter.IntegrationTarget target = serviceRouter.parseIntegrationUri(uri);
        if (target != null && !"lambda".equals(target.service())) {
            return invokeService(region, target, integration, routeKey, eventJson, stageVariables,
                    effectiveRequestTemplates, effectiveResponseTemplates);
        }

        String functionName = extractFunctionName(uri);
        if (functionName == null || functionName.isEmpty()) {
            LOG.debugv("Could not extract function name from integration URI: {0}", uri);
            return new IntegrationResult(500, null, "No Lambda function in integration URI: " + uri);
        }

        requireLambdaAccess(integration, region, routeKey, eventJson, stageVariables, functionName);

        // Apply request template transformation
        String transformedPayload = applyRequestTemplate(eventJson, effectiveRequestTemplates,
                integration.getTemplateSelectionExpression(), stageVariables);

        LOG.debugv("Invoking Lambda function {0} for AWS integration", functionName);

        InvokeResult result = lambdaService.invokeTarget(region, functionName,
                transformedPayload.getBytes(StandardCharsets.UTF_8), InvocationType.RequestResponse);

        int statusCode = 200;
        String body = null;
        String functionError = result.getFunctionError();

        byte[] payload = result.getPayload();
        if (payload != null && payload.length > 0) {
            body = new String(payload, StandardCharsets.UTF_8);
        }

        // Apply response template transformation
        if (body != null) {
            body = applyResponseTemplate(eventJson, body, effectiveResponseTemplates,
                    integration.getTemplateSelectionExpression(), stageVariables, statusCode);
        }

        return new IntegrationResult(statusCode, body, functionError);
    }

    /**
     * Whether API Gateway may invoke the function of a Lambda integration. As for the SQS integration, the source
     * ARN names the API, the stage and the route, and an integration with {@code credentialsArn} calls as that
     * role, which has to exist in the API's account, trust API Gateway and be allowed the invocation: a role
     * without the grant is refused whatever the function policy says, and a role in another account is refused.
     * An integration without it is decided by the function policy alone, whose {@code aws:SourceArn} condition is
     * that same ARN. The caller-passthrough {@code credentials} value names no role either, because a WebSocket
     * frame arrives over a connection no AWS principal signed, so such an integration is decided by that policy too.
     * The Region is the function's when its reference names one, since Lambda authorizes the call
     * in the Region it is invoked in. A refusal fails the route, which answers {@code Internal server error}.
     */
    private void requireLambdaAccess(Integration integration, String apiRegion, String routeKey, String eventJson,
                                     Map<String, String> stageVariables, String functionName) {
        if (integrationAuthorizer == null) {
            return;
        }
        String account = regionResolver.getAccountId();
        String region = LambdaArnUtils.invokeRegion(functionName, apiRegion);
        String sourceArn = routeSourceArn(eventJson, region, routeKey);
        String functionArn = LambdaArnUtils.functionArn(functionName, AwsArnUtils.parse(sourceArn).partition(),
                region, account);
        String credentials = substituteStageVariables(integration.getCredentialsArn(), stageVariables);
        String uri = substituteStageVariables(integration.getIntegrationUri(), stageVariables);
        if (!integrationAuthorizer.mayInvokeFunction(credentials, uri, functionArn, region, sourceArn, account, null)) {
            throw new AwsException("AccessDeniedException", "API Gateway is not allowed to invoke " + functionArn
                    + " for integration " + integration.getIntegrationId(), 403);
        }
    }

    /**
     * The route's execute-api ARN, which names the API, the stage and the route. A policy of an integrated
     * resource matches it as {@code aws:SourceArn}, and it is built in the Region the call is authorized in,
     * which for a Lambda integration is the function's when its reference names one, and in that Region's partition
     * as the deployment resolves it ({@link RegionResolver#partitionForRegion}), as the checked resources are.
     */
    private String routeSourceArn(String eventJson, String region, String routeKey) {
        JsonNode context;
        try {
            context = objectMapper.readTree(eventJson).path("requestContext");
        } catch (JacksonException e) {
            throw new IllegalStateException("The route event is not JSON", e);
        }
        return regionResolver.buildArn("execute-api", region, regionResolver.getAccountId(),
                JsonNodes.asText(context.path("apiId")) + "/" + JsonNodes.asText(context.path("stage"))
                        + "/" + routeKey);
    }

    /**
     * Calls the AWS service an {@code AWS} integration names, the way a REST API's AWS integration does: the request
     * template renders the service request. A {@code path/} URI carries no action, so its body is a query-protocol
     * form; an SQS path names the queue's account and name, and a {@code QueueUrl} in the template wins. An
     * {@code action/} URI names the action, and a service that speaks the query protocol gets a form request when
     * the mapped {@code Content-Type} is a form or {@code integration.request.querystring.*} mappings name the
     * request's parameters, which AWS sends on the query string; otherwise the body is the action's JSON request.
     * A parameter the form body sets wins over the query string's. With no request template the client's message is
     * the body, as AWS passes a request body through. The call runs in a request scope of its own, as one service
     * calls another ({@link RequestScopes#callAsService}), since a frame arrives outside any HTTP request and some
     * handlers read the scope. A call API Gateway may not make fails the route. An answer of 400 or more is logged
     * and goes through the response template its status selects, as an {@code HTTP} integration's does.
     */
    private IntegrationResult invokeService(String apiRegion, AwsServiceRouter.IntegrationTarget target,
                                            Integration integration, String routeKey, String eventJson,
                                            Map<String, String> stageVariables,
                                            Map<String, String> requestTemplates,
                                            Map<String, String> responseTemplates) {
        String service = target.service();
        if (target.action() == null && (!AwsServiceRouter.speaksQuery(service) || target.path() == null)) {
            throw new AwsException("UnsupportedOperation",
                    "Unsupported AWS service integration for a WebSocket API: " + integration.getIntegrationUri(), 400);
        }
        JsonNode event = readEvent(eventJson);
        WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                integration.getRequestParameters(), event, stageVariables, valueResolver);
        String template = selectTemplate(requestTemplates, integration.getTemplateSelectionExpression());
        String body = template == null || template.isEmpty() ? JsonNodes.asText(event.path("body"), "")
                : applyRequestTemplate(eventJson, requestTemplates, integration.getTemplateSelectionExpression(),
                        stageVariables);
        String region = target.region() == null || target.region().isBlank() ? apiRegion : target.region();
        boolean formBody = target.action() == null || isForm(mapped.headers().get(CONTENT_TYPE_HEADER));
        boolean query = target.action() == null
                || AwsServiceRouter.speaksQuery(service) && (formBody || !mapped.querystring().isEmpty());

        Response response;
        if (query) {
            MultivaluedMap<String, String> params = formBody
                    ? AwsServiceRouter.parseFormUrlEncoded(body) : new MultivaluedHashMap<>();
            mapped.querystring().forEach((name, value) -> params.putIfAbsent(name, List.of(value)));
            if (target.action() != null) {
                params.putSingle("Action", target.action());
            }
            if ("sqs".equals(service) && target.path() != null && params.getFirst("QueueUrl") == null) {
                params.putSingle("QueueUrl",
                        target.path().contains("/") ? "sqs://queue/" + target.path() : target.path());
            }
            requireServiceAccess(integration, service, params.getFirst("Action"), SentRequest.form(params), region,
                    apiRegion, routeKey, eventJson, stageVariables);
            response = RequestScopes.callAsService(null, region,
                    () -> serviceRouter.invokeQuery(service, params, region));
        } else {
            JsonNode request = readServiceRequest(body, service, target.action());
            requireServiceAccess(integration, service, target.action(), SentRequest.json(request), region,
                    apiRegion, routeKey, eventJson, stageVariables);
            // A frame is signed by nobody, so credentials that pass the caller through name none.
            IntegrationCaller caller = IntegrationCaller.of(
                    substituteStageVariables(integration.getCredentialsArn(), stageVariables), null);
            response = RequestScopes.callAsService(null, region,
                    () -> serviceRouter.invoke(service, target.action(), request, region, caller));
        }

        String responseBody = responseText(response);
        if (response.getStatus() >= 400) {
            LOG.warnv("{0} refused the request of integration {1} with {2}: {3}", service,
                    integration.getIntegrationId(), response.getStatus(), responseBody);
        }
        responseBody = applyResponseTemplate(eventJson, responseBody, responseTemplates,
                integration.getTemplateSelectionExpression(), stageVariables, response.getStatus());
        return new IntegrationResult(response.getStatus(), responseBody, null);
    }

    private static boolean isForm(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith(FORM_URLENCODED);
    }

    /** The JSON request an {@code action/} integration's rendered body is; an empty body is an empty request. */
    private JsonNode readServiceRequest(String body, String service, String action) {
        if (body == null || body.isBlank()) {
            return JsonNodeFactory.instance.objectNode();
        }
        try {
            return objectMapper.readTree(body);
        } catch (JacksonException e) {
            throw new AwsException("SerializationException",
                    "The request template of a " + service + ":" + action + " integration did not render JSON", 400);
        }
    }

    /**
     * A service response's body as text: a query reply's XML as it is, and any other entity as the JSON the service
     * answers with; empty when it has none.
     */
    private String responseText(Response response) {
        Object entity = response.getEntity();
        if (entity == null) {
            return "";
        }
        return entity instanceof String text ? text : objectMapper.writeValueAsString(entity);
    }

    /**
     * Fails the route unless API Gateway may make this call, as
     * {@link ApiGatewayIntegrationAuthorizer#serviceRequestRefusal} decides it. The source ARN names the API, the
     * stage and the route. A request without an action is left for the dispatch to refuse.
     */
    private void requireServiceAccess(Integration integration, String service, String action, SentRequest request,
                                      String region, String apiRegion, String routeKey, String eventJson,
                                      Map<String, String> stageVariables) {
        if (integrationAuthorizer == null || action == null || action.isBlank()) {
            return;
        }
        String credentials = substituteStageVariables(integration.getCredentialsArn(), stageVariables);
        Optional<String> refusal = integrationAuthorizer.serviceRequestRefusal(credentials, service, action, request,
                region, routeSourceArn(eventJson, apiRegion, routeKey), regionResolver.getAccountId());
        if (refusal.isPresent()) {
            throw new AwsException("AccessDeniedException", "API Gateway may not call " + service + ":" + action
                    + " for integration " + integration.getIntegrationId() + ": " + refusal.get(), 403);
        }
    }

    /**
     * Invoke an HTTP endpoint via HTTP_PROXY integration (passthrough, no VTL transformation).
     * Sends an empty body on $connect and $disconnect, or the raw WebSocket message payload on
     * MESSAGE routes, applying integration requestParameters and forwarding $connect upgrade
     * query parameters and non-hop-by-hop headers.
     */
    private IntegrationResult invokeHttpProxy(Integration integration, String eventJson,
                                              Map<String, String> stageVariables) {
        String uri = integration.getIntegrationUri();
        uri = substituteStageVariables(uri, stageVariables);

        if (uri == null || uri.isEmpty()) {
            LOG.debugv("HTTP_PROXY integration URI is null or empty");
            return new IntegrationResult(500, null, "HTTP_PROXY integration has no URI");
        }

        LOG.debugv("Forwarding event to HTTP_PROXY endpoint: {0}", uri);

        try {
            JsonNode event = readEvent(eventJson);
            String eventType = JsonNodes.asText(event.path("requestContext").path("eventType"), "");
            boolean isConnect = "CONNECT".equals(eventType);
            boolean isDisconnect = "DISCONNECT".equals(eventType);

            byte[] payload;
            if (isConnect || isDisconnect) {
                payload = new byte[0];
            } else {
                String bodyText = JsonNodes.asText(event.path("body"), "");
                payload = event.path("isBase64Encoded").asBoolean(false)
                        ? Base64.getDecoder().decode(bodyText)
                        : bodyText.getBytes(StandardCharsets.UTF_8);
            }

            WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                    integration.getRequestParameters(), event, stageVariables, valueResolver);

            Map<String, List<String>> outboundHeaders = backendHeaders(
                    integration.getRequestParameters(), event, isConnect, mapped);
            URI target = backendTargetUri(URI.create(uri), event, isConnect, mapped.querystring());

            HttpBackendResponse response = postToHttpEndpoint(target, payload, outboundHeaders);
            Map<String, List<String>> upgradeHeaders = isConnect
                    && response.statusCode() >= 200 && response.statusCode() <= 299
                    ? extractUpgradeResponseHeaders(response.headers())
                    : null;
            return new IntegrationResult(response.statusCode(), response.body(), null, upgradeHeaders);
        } catch (Exception e) {
            LOG.debugv("HTTP_PROXY integration call failed: {0}", e.getMessage());
            return new IntegrationResult(500, null, "HTTP_PROXY integration error: " + e.getMessage());
        }
    }

    /**
     * The headers of a request to an {@code HTTP} or {@code HTTP_PROXY} backend: the integration's
     * {@code integration.request.header.*} mappings, with {@code application/json} unless one sets a
     * Content-Type, and on {@code isConnect}, the handshake's own headers that {@code HTTP_PROXY} forwards.
     */
    private Map<String, List<String>> backendHeaders(Map<String, String> requestParameters,
                                                     JsonNode event, boolean isConnect,
                                                     WebSocketRequestParameters.Mapped mapped) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        if (isConnect) {
            Map<String, List<String>> inbound = extractInboundHeaders(event);
            Set<String> excluded = HttpRelay.hopByHop(inbound);
            excluded.addAll(REQUEST_EXCLUDED_HEADERS);
            for (Map.Entry<String, List<String>> entry : inbound.entrySet()) {
                if (excluded.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                headers.put(entry.getKey(), entry.getValue());
            }
        }

        // Strip client-supplied headers that a context.* mapping targets when the source resolves to null.
        if (requestParameters != null) {
            for (Map.Entry<String, String> entry : requestParameters.entrySet()) {
                String destination = entry.getKey();
                String source = entry.getValue();
                if (destination != null && destination.startsWith(HEADER_MAPPING_PREFIX)
                        && source != null && source.startsWith(CONTEXT_SOURCE_PREFIX)) {
                    String headerName = destination.substring(HEADER_MAPPING_PREFIX.length());
                    if (!mapped.headers().containsKey(headerName)) {
                        headers.remove(headerName);
                    }
                }
            }
        }

        for (Map.Entry<String, String> entry : mapped.headers().entrySet()) {
            String name = entry.getKey();
            if (isExcludedRequestHeader(name)) {
                continue;
            }
            headers.remove(name);
            headers.put(name, List.of(entry.getValue()));
        }

        if (!headers.containsKey(CONTENT_TYPE_HEADER)) {
            headers.put(CONTENT_TYPE_HEADER, List.of(APPLICATION_JSON));
        }

        return headers;
    }

    private static boolean isExcludedRequestHeader(String name) {
        return HttpRelay.isHopByHop(name)
                || REQUEST_EXCLUDED_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }

    static Set<String> excludedUpgradeResponseHeaders(Map<String, List<String>> headers) {
        Set<String> excluded = HttpRelay.hopByHop(headers);
        excluded.addAll(UPGRADE_RESPONSE_EXCLUDED_HEADERS);
        return excluded;
    }

    private static Map<String, List<String>> extractInboundHeaders(JsonNode event) {
        Map<String, List<String>> inbound = new LinkedHashMap<>();
        JsonNode multiHeaders = event.path("multiValueHeaders");
        if (multiHeaders.isObject()) {
            for (Map.Entry<String, JsonNode> entry : multiHeaders.properties()) {
                List<String> values = new ArrayList<>();
                if (entry.getValue().isArray()) {
                    for (JsonNode val : entry.getValue()) {
                        String text = JsonNodes.asText(val, null);
                        if (text != null) {
                            values.add(text);
                        }
                    }
                }
                if (!values.isEmpty()) {
                    inbound.put(entry.getKey(), values);
                }
            }
        } else if (event.path("headers").isObject()) {
            for (Map.Entry<String, JsonNode> entry : event.path("headers").properties()) {
                String text = JsonNodes.asText(entry.getValue(), null);
                if (text != null) {
                    inbound.put(entry.getKey(), List.of(text));
                }
            }
        }
        return inbound;
    }

    /**
     * The backend URI with the integration's {@code integration.request.querystring.*} mappings in its query
     * string, and on {@code isConnect}, the handshake's query string parameters that {@code HTTP_PROXY} forwards.
     */
    private URI backendTargetUri(URI baseUri, JsonNode event, boolean isConnect,
                                 Map<String, String> mappedQuery) {
        StringJoiner queryJoiner = new StringJoiner("&");

        String existingRawQuery = baseUri.getRawQuery();
        if (existingRawQuery != null && !existingRawQuery.isEmpty()) {
            for (String part : existingRawQuery.split("&")) {
                if (part.isEmpty()) {
                    continue;
                }
                int eq = part.indexOf('=');
                String rawKey = eq >= 0 ? part.substring(0, eq) : part;
                String decodedKey = decodeQueryComponent(rawKey);
                if (!mappedQuery.containsKey(rawKey) && !mappedQuery.containsKey(decodedKey)) {
                    queryJoiner.add(part);
                }
            }
        }

        Map<String, List<String>> dynamicParams = new LinkedHashMap<>();
        if (isConnect) {
            JsonNode multiQuery = event.path("multiValueQueryStringParameters");
            if (multiQuery.isObject()) {
                for (Map.Entry<String, JsonNode> entry : multiQuery.properties()) {
                    List<String> values = new ArrayList<>();
                    if (entry.getValue().isArray()) {
                        for (JsonNode val : entry.getValue()) {
                            String text = JsonNodes.asText(val, null);
                            if (text != null) {
                                values.add(text);
                            }
                        }
                    }
                    if (!values.isEmpty()) {
                        dynamicParams.put(entry.getKey(), values);
                    }
                }
            } else if (event.path("queryStringParameters").isObject()) {
                for (Map.Entry<String, JsonNode> entry : event.path("queryStringParameters").properties()) {
                    String text = JsonNodes.asText(entry.getValue(), null);
                    if (text != null) {
                        dynamicParams.put(entry.getKey(), List.of(text));
                    }
                }
            }
        }

        for (Map.Entry<String, String> entry : mappedQuery.entrySet()) {
            dynamicParams.put(entry.getKey(), List.of(entry.getValue()));
        }

        for (Map.Entry<String, List<String>> entry : dynamicParams.entrySet()) {
            String encodedKey = encodeQueryComponent(entry.getKey());
            for (String value : entry.getValue()) {
                queryJoiner.add(encodedKey + "=" + encodeQueryComponent(value));
            }
        }

        String combinedQuery = queryJoiner.toString();
        return withRawQuery(baseUri, combinedQuery);
    }

    private static String encodeQueryComponent(String component) {
        return URLEncoder.encode(component, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String decodeQueryComponent(String raw) {
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }

    private static URI withRawQuery(URI base, String rawQuery) {
        String baseStr = base.toString();
        int fragmentIdx = baseStr.indexOf('#');
        String fragment = fragmentIdx >= 0 ? baseStr.substring(fragmentIdx) : "";
        String withoutFragment = fragmentIdx >= 0 ? baseStr.substring(0, fragmentIdx) : baseStr;
        int queryIdx = withoutFragment.indexOf('?');
        String withoutQuery = queryIdx >= 0 ? withoutFragment.substring(0, queryIdx) : withoutFragment;
        if (rawQuery == null || rawQuery.isEmpty()) {
            return URI.create(withoutQuery + fragment);
        }
        return URI.create(withoutQuery + "?" + rawQuery + fragment);
    }

    private static Map<String, List<String>> extractUpgradeResponseHeaders(Map<String, List<String>> backendHeaders)
            throws IOException {
        if (backendHeaders == null || backendHeaders.isEmpty()) {
            return null;
        }
        Set<String> excluded = excludedUpgradeResponseHeaders(backendHeaders);
        Map<String, List<String>> upgradeHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : backendHeaders.entrySet()) {
            String name = entry.getKey();
            if (name == null || name.startsWith(":")) {
                continue;
            }
            if (excluded.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values == null || values.isEmpty()) {
                continue;
            }
            List<String> retained = new ArrayList<>(values.size());
            for (String value : values) {
                PinnedHttpClient.requireValidHeader(name, value);
                retained.add(value);
            }
            upgradeHeaders.put(name, retained);
        }
        return upgradeHeaders.isEmpty() ? null : upgradeHeaders;
    }

    /**
     * Invoke an HTTP endpoint via HTTP integration with VTL template transformation.
     * Applies requestTemplates to transform the event before forwarding, and
     * responseTemplates to transform the HTTP response before returning, and sends the integration's
     * {@code integration.request.header.*} and {@code integration.request.querystring.*} mappings as the request's
     * headers and query string, as AWS does.
     * Stage variable substitution is applied to the integrationUri (Requirement 3.3).
     */
    private IntegrationResult invokeHttp(Integration integration, String eventJson,
                                         Map<String, String> stageVariables,
                                         Map<String, String> requestTemplates,
                                         Map<String, String> responseTemplates) {
        String uri = integration.getIntegrationUri();
        uri = substituteStageVariables(uri, stageVariables);

        if (uri == null || uri.isEmpty()) {
            LOG.debugv("HTTP integration URI is null or empty");
            return new IntegrationResult(500, null, "HTTP integration has no URI");
        }

        // Use passed templates, falling back to integration model's templates
        Map<String, String> effectiveRequestTemplates = (requestTemplates != null && !requestTemplates.isEmpty())
                ? requestTemplates
                : integration.getRequestTemplates();
        Map<String, String> effectiveResponseTemplates = (responseTemplates != null && !responseTemplates.isEmpty())
                ? responseTemplates
                : integration.getResponseTemplates();

        // Apply request template transformation (Requirement 3.1)
        String transformedPayload = applyRequestTemplate(eventJson, effectiveRequestTemplates,
                integration.getTemplateSelectionExpression(), stageVariables);

        LOG.debugv("Forwarding transformed event to HTTP endpoint: {0}", uri);

        try {
            JsonNode event = readEvent(eventJson);
            WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                    integration.getRequestParameters(), event, stageVariables, valueResolver);
            URI target = backendTargetUri(URI.create(uri), event, false, mapped.querystring());
            HttpBackendResponse response = postToHttpEndpoint(target,
                    transformedPayload.getBytes(StandardCharsets.UTF_8),
                    backendHeaders(integration.getRequestParameters(), event, false, mapped));
            int statusCode = response.statusCode();
            String body = response.body();

            // Apply response template transformation (Requirement 3.2)
            if (body != null) {
                body = applyResponseTemplate(eventJson, body, effectiveResponseTemplates,
                        integration.getTemplateSelectionExpression(), stageVariables, statusCode);
            }

            return new IntegrationResult(statusCode, body, null);
        } catch (Exception e) {
            LOG.debugv("HTTP integration call failed: {0}", e.getMessage());
            return new IntegrationResult(500, null, "HTTP integration error: " + e.getMessage());
        }
    }

    private HttpBackendResponse postToHttpEndpoint(URI target, byte[] payload, Map<String, List<String>> headers)
            throws IOException, InterruptedException {
        if (HTTP_SCHEME.equalsIgnoreCase(target.getScheme())) {
            return postToPinnedHttpEndpoint(target, payload, headers);
        }

        resolveNonMetadataTarget(target.getHost());
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder().uri(target);
        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                String name = entry.getKey();
                if (isExcludedRequestHeader(name)) {
                    continue;
                }
                for (String value : entry.getValue()) {
                    PinnedHttpClient.requireValidHeader(name, value);
                    requestBuilder.header(name, value);
                }
            }
        }
        HttpRequest request = requestBuilder
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        return new HttpBackendResponse(response.statusCode(), response.body(), response.headers().map());
    }

    private InetAddress[] resolveNonMetadataTarget(String host) throws IOException {
        if (host == null || host.isBlank()) {
            throw new IOException("integration URI has no host");
        }
        return SsrfProtection.rejectMetadataAddresses(addressResolver.resolve(host), host);
    }

    /**
     * Sends the payload to the address the host resolved to, instead of letting a client resolve
     * the name a second time. The shared {@link PinnedHttpClient} owns the request writing and the
     * bounded response parsing, so HTTP_PROXY and the WebSocket integrations keep the same limits.
     */
    private HttpBackendResponse postToPinnedHttpEndpoint(URI target, byte[] payload,
                                                         Map<String, List<String>> headers) throws IOException {
        InetAddress[] targets = resolveNonMetadataTarget(target.getHost());
        PinnedHttpClient.Response response = PinnedHttpClient.send(
                targets[0], target, "POST", null,
                headers,
                payload, BACKEND_TIMEOUT);
        return new HttpBackendResponse(
                response.statusCode(), new String(response.body(), StandardCharsets.UTF_8), response.headers());
    }

    /**
     * Handle a MOCK integration — no backend invocation.
     * Evaluates templateSelectionExpression against requestTemplates to determine status code,
     * then selects matching responseTemplate.
     * Stage variable substitution is applied to the integrationUri and templateSelectionExpression
     * per Requirement 8.4 (all integration types).
     *
     * If no request templates are provided but templateSelectionExpression is a numeric value,
     * it is used directly as the status code. This allows MOCK integrations to return non-200
     * status codes without requiring template configuration.
     */
    private IntegrationResult invokeMock(Integration integration,
                                         Map<String, String> stageVariables,
                                         Map<String, String> requestTemplates,
                                         Map<String, String> responseTemplates) {
        // Apply stage variable substitution to integrationUri (Requirement 8.4)
        String uri = integration.getIntegrationUri();
        if (uri != null) {
            substituteStageVariables(uri, stageVariables);
        }

        int statusCode = 200;
        String body = null;

        String templateSelectionExpression = integration.getTemplateSelectionExpression();
        // Apply stage variable substitution to templateSelectionExpression
        if (templateSelectionExpression != null) {
            templateSelectionExpression = substituteStageVariables(templateSelectionExpression, stageVariables);
        }

        // Evaluate request templates to determine status code
        if (templateSelectionExpression != null && requestTemplates != null && !requestTemplates.isEmpty()) {
            // The templateSelectionExpression for mock integrations typically evaluates to a status code
            // Try to find a matching request template key
            String matchedKey = null;
            for (String key : requestTemplates.keySet()) {
                if (templateSelectionExpression.contains(key) || key.equals(templateSelectionExpression)) {
                    matchedKey = key;
                    break;
                }
            }
            if (matchedKey != null) {
                try {
                    statusCode = Integer.parseInt(matchedKey);
                } catch (NumberFormatException e) {
                    // Key is not a numeric status code, keep default 200
                }
            }
        } else if (templateSelectionExpression != null && (requestTemplates == null || requestTemplates.isEmpty())) {
            // No request templates provided — try to parse templateSelectionExpression directly as a status code.
            // This supports MOCK integrations configured with a numeric templateSelectionExpression
            // to return a specific status code without requiring template maps.
            try {
                statusCode = Integer.parseInt(templateSelectionExpression);
            } catch (NumberFormatException e) {
                // Not a numeric value, keep default 200
            }
        }

        // Select matching response template
        if (responseTemplates != null && !responseTemplates.isEmpty()) {
            String statusStr = String.valueOf(statusCode);
            body = responseTemplates.get(statusStr);
            if (body == null) {
                // Try to find a default or first available template
                body = responseTemplates.values().stream().findFirst().orElse(null);
            }
        }

        return new IntegrationResult(statusCode, body, null);
    }

    /**
     * Apply a request template (VTL). {@code $input} is the event's message body and {@code $context} its
     * request context: the proxy event itself is a Lambda contract that mapping templates never see.
     * Uses templateSelectionExpression to select which template to apply.
     * Falls back to the first available template if no match is found.
     *
     * @param eventJson                    the proxy event JSON
     * @param requestTemplates             the request templates map (keyed by content type or selection key)
     * @param templateSelectionExpression   expression to select which template to use
     * @param stageVariables               stage variables for VTL context
     * @return the transformed payload, or the original eventJson if no template applies
     */
    private String applyRequestTemplate(String eventJson, Map<String, String> requestTemplates,
                                        String templateSelectionExpression,
                                        Map<String, String> stageVariables) {
        if (requestTemplates == null || requestTemplates.isEmpty()) {
            return eventJson;
        }

        String template = selectTemplate(requestTemplates, templateSelectionExpression);
        if (template == null || template.isEmpty()) {
            return eventJson;
        }

        JsonNode event = readEvent(eventJson);
        return evaluate(template, JsonNodes.asText(event.path("body"), ""), event, stageVariables);
    }

    /**
     * Apply a response template (VTL) to transform the integration response. {@code $input} is that
     * response and {@code $context} the request context the request template saw.
     * Uses templateSelectionExpression to select which template to apply.
     * Falls back to matching by status code, then the first available template.
     *
     * @param eventJson                    the proxy event JSON
     * @param responseBody                 the integration response body
     * @param responseTemplates            the response templates map (keyed by status code or selection key)
     * @param templateSelectionExpression   expression to select which template to use
     * @param stageVariables               stage variables for VTL context
     * @param statusCode                   the response status code
     * @return the transformed response body, or the original if no template applies
     */
    private String applyResponseTemplate(String eventJson, String responseBody, Map<String, String> responseTemplates,
                                         String templateSelectionExpression,
                                         Map<String, String> stageVariables, int statusCode) {
        if (responseTemplates == null || responseTemplates.isEmpty()) {
            return responseBody;
        }

        // Try to select template by templateSelectionExpression first, then by status code
        String template = selectTemplate(responseTemplates, templateSelectionExpression);
        if (template == null) {
            template = responseTemplates.get(String.valueOf(statusCode));
        }
        if (template == null) {
            // Fall back to first available template
            template = responseTemplates.values().stream().findFirst().orElse(null);
        }
        if (template == null || template.isEmpty()) {
            return responseBody;
        }

        return evaluate(template, responseBody, readEvent(eventJson), stageVariables);
    }

    private String evaluate(String template, String input, JsonNode event, Map<String, String> stageVariables) {
        Map<String, Object> requestContext = objectMapper.convertValue(
                event.path("requestContext"), new TypeReference<Map<String, Object>>() {});
        VtlTemplateEngine.VtlContext vtlCtx = new VtlTemplateEngine.VtlContext(
                input, Map.of(), Map.of(), Map.of(), "", "", "", "", "000000000000",
                stageVariables != null ? stageVariables : Map.of(), null, requestContext);
        return vtlEngine.evaluate(template, vtlCtx).body();
    }

    private JsonNode readEvent(String eventJson) {
        try {
            return objectMapper.readTree(eventJson);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable WebSocket proxy event", e);
        }
    }

    /**
     * Select a template from the templates map using the templateSelectionExpression.
     * The expression is matched against template keys.
     *
     * @param templates                    the templates map
     * @param templateSelectionExpression   the selection expression
     * @return the selected template value, or null if no match
     */
    private String selectTemplate(Map<String, String> templates, String templateSelectionExpression) {
        if (templates == null || templates.isEmpty()) {
            return null;
        }

        if (templateSelectionExpression != null && !templateSelectionExpression.isEmpty()) {
            // Try exact match with the expression value
            String template = templates.get(templateSelectionExpression);
            if (template != null) {
                return template;
            }
            // Try to find a key that the expression contains or matches
            for (Map.Entry<String, String> entry : templates.entrySet()) {
                if (templateSelectionExpression.contains(entry.getKey())
                        || entry.getKey().equals(templateSelectionExpression)) {
                    return entry.getValue();
                }
            }
        }

        // Fall back to first available template
        return templates.values().stream().findFirst().orElse(null);
    }

    /**
     * Extract Lambda function name from an integration URI.
     * Delegates to {@link LambdaArnUtils#extractFunctionReferenceFromUri(String)}.
     *
     * @param uri the integration URI (Lambda ARN or function name)
     * @return the extracted function name, or null if not parseable
     */
    String extractFunctionName(String uri) {
        return LambdaArnUtils.extractFunctionReferenceFromUri(uri);
    }

    /**
     * Perform stage variable substitution on a URI.
     * Replaces all ${stageVariables.variableName} occurrences with the corresponding
     * value from the stageVariables map. Undefined variables are replaced with empty string.
     *
     * @param uri            the URI containing stage variable references
     * @param stageVariables the stage variables map (may be null or empty)
     * @return the URI with all stage variable references substituted
     */
    String substituteStageVariables(String uri, Map<String, String> stageVariables) {
        return StageVariables.substitute(uri, stageVariables);
    }
}

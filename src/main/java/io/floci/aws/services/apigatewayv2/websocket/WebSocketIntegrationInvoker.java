package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.StageVariables;
import io.floci.aws.services.apigateway.VtlTemplateEngine;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.proxy.ContextValueResolver;
import io.floci.aws.services.apigatewayv2.proxy.PinnedHttpClient;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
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
import tools.jackson.databind.node.ObjectNode;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(10);
    /** Headers {@link HttpClient} refuses to have set; it writes them itself. */
    private static final Set<String> CLIENT_OWNED_HEADERS =
            Set.of("connection", "content-length", "expect", "host", "upgrade");

    private final LambdaService lambdaService;
    private final AwsServiceRouter serviceRouter;
    private final ObjectMapper objectMapper;
    private final VtlTemplateEngine vtlEngine;
    private final HttpClient httpClient;
    private final AddressResolver addressResolver;
    private final ApiGatewayIntegrationAuthorizer integrationAuthorizer;
    private final RegionResolver regionResolver;
    private final Instance<StoredResourceArns> storedResourceArns;
    private final ResolvedServiceCatalog catalog;
    private final ContextValueResolver valueResolver;

    @Inject
    public WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                       ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                       EmulatorConfig config, ApiGatewayIntegrationAuthorizer integrationAuthorizer,
                                       RegionResolver regionResolver, Instance<StoredResourceArns> storedResourceArns,
                                       ResolvedServiceCatalog catalog) {
        this(lambdaService, serviceRouter, objectMapper, vtlEngine, InetAddress::getAllByName,
                ContainerCaBundle.sslContext(config).orElse(null), integrationAuthorizer, regionResolver,
                storedResourceArns, catalog);
    }

    public WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                       ObjectMapper objectMapper, VtlTemplateEngine vtlEngine) {
        this(lambdaService, serviceRouter, objectMapper, vtlEngine, InetAddress::getAllByName);
    }

    WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                AddressResolver addressResolver) {
        this(lambdaService, serviceRouter, objectMapper, vtlEngine, addressResolver, null, null, null, null, null);
    }

    private WebSocketIntegrationInvoker(LambdaService lambdaService, AwsServiceRouter serviceRouter,
                                        ObjectMapper objectMapper, VtlTemplateEngine vtlEngine,
                                        AddressResolver addressResolver, SSLContext sslContext,
                                        ApiGatewayIntegrationAuthorizer integrationAuthorizer, RegionResolver regionResolver,
                                        Instance<StoredResourceArns> storedResourceArns,
                                        ResolvedServiceCatalog catalog) {
        this.lambdaService = lambdaService;
        this.serviceRouter = serviceRouter;
        this.objectMapper = objectMapper;
        this.vtlEngine = vtlEngine;
        this.httpClient = ContainerCaBundle.httpClientBuilder(sslContext).build();
        this.addressResolver = addressResolver;
        this.integrationAuthorizer = integrationAuthorizer;
        this.regionResolver = regionResolver;
        this.storedResourceArns = storedResourceArns;
        this.catalog = catalog;
        this.valueResolver = new ContextValueResolver(objectMapper);
    }

    @FunctionalInterface
    interface AddressResolver {
        InetAddress[] resolve(String host) throws IOException;
    }

    private record HttpBackendResponse(int statusCode, String body) {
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
                                    Map<String, String> headers) {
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
        Map<String, String> responseHeaders = null;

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
                        responseHeaders.put(field.getKey(), JsonNodes.asText(field.getValue()));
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
        if (!integrationAuthorizer.mayCallWithoutCallerIdentity(credentials, "lambda:InvokeFunction", functionArn,
                region, sourceArn, account)) {
            throw new AwsException("AccessDeniedException", "API Gateway is not allowed to invoke " + functionArn
                    + " for integration " + integration.getIntegrationId(), 403);
        }
    }

    /**
     * The route's execute-api ARN, which names the API, the stage and the route. A policy of an integrated
     * resource matches it as {@code aws:SourceArn}, and it is built in the Region the call is authorized in,
     * which for a Lambda integration is the function's when its reference names one.
     */
    private String routeSourceArn(String eventJson, String region, String routeKey) {
        JsonNode context;
        try {
            context = objectMapper.readTree(eventJson).path("requestContext");
        } catch (JacksonException e) {
            throw new IllegalStateException("The route event is not JSON", e);
        }
        return AwsArnUtils.Arn.of("execute-api", region, regionResolver.getAccountId(),
                JsonNodes.asText(context.path("apiId")) + "/" + JsonNodes.asText(context.path("stage"))
                        + "/" + routeKey).toString();
    }

    /**
     * Calls the AWS service an {@code AWS} integration names, the way a REST API's AWS integration does: the request
     * template renders the service request. A {@code path/} URI carries no action, so its body is a query-protocol
     * form; an SQS path names the queue's account and name, and a {@code QueueUrl} in the template wins. An
     * {@code action/} URI names the action, and a service that speaks the query protocol gets a form request when
     * the mapped {@code Content-Type} is a form or {@code integration.request.querystring.*} mappings name the
     * request's parameters, which AWS sends on the query string; otherwise the body is the action's JSON request.
     * A parameter the form body sets wins over the query string's. With no request template the client's message is
     * the body, as AWS passes a request body through. A call API Gateway may not make, and an answer of 400 or more,
     * fails the route.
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
                params.putIfAbsent("Action", List.of(target.action()));
            }
            if ("sqs".equals(service) && target.path() != null && params.getFirst("QueueUrl") == null) {
                params.putSingle("QueueUrl",
                        target.path().contains("/") ? "sqs://queue/" + target.path() : target.path());
            }
            ObjectNode members = JsonNodeFactory.instance.objectNode();
            params.forEach((member, values) -> {
                if (!values.isEmpty()) {
                    members.put(member, values.getFirst());
                }
            });
            requireServiceAccess(integration, service, params.getFirst("Action"), members, region, apiRegion,
                    routeKey, eventJson, stageVariables);
            response = serviceRouter.invokeQuery(service, params, region);
        } else {
            JsonNode request = readServiceRequest(body, service, target.action());
            requireServiceAccess(integration, service, target.action(), request, region, apiRegion, routeKey,
                    eventJson, stageVariables);
            response = serviceRouter.invoke(service, target.action(), request, region);
        }

        String responseBody = responseText(response);
        if (response.getStatus() >= 400) {
            throw new AwsException("InternalFailure", service + " answered integration "
                    + integration.getIntegrationId() + " with " + response.getStatus() + ": " + responseBody, 500);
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

    /** A service response's body as text, a JSON entity serialized; empty when it has none. */
    private String responseText(Response response) {
        Object entity = response.getEntity();
        if (entity instanceof JsonNode node) {
            return objectMapper.writeValueAsString(node);
        }
        return entity != null ? entity.toString() : "";
    }

    /**
     * Fails the route unless API Gateway may make this call. The source ARN names the API, the stage and the route.
     * The checks are the ones the same request made directly needs ({@link #serviceChecks}). An integration with
     * {@code credentialsArn} calls as that role; one without, and one naming the caller-passthrough value, which no
     * signed caller stands behind on a WebSocket route, is decided by the target's resource policy alone. A request
     * without an action is left for the dispatch to refuse.
     */
    private void requireServiceAccess(Integration integration, String service, String action, JsonNode request,
                                      String region, String apiRegion, String routeKey, String eventJson,
                                      Map<String, String> stageVariables) {
        if (integrationAuthorizer == null || action == null || action.isBlank()) {
            return;
        }
        String account = regionResolver.getAccountId();
        String sourceArn = routeSourceArn(eventJson, apiRegion, routeKey);
        String credentials = substituteStageVariables(integration.getCredentialsArn(), stageVariables);
        for (RequestChecks.Check check : serviceChecks(service, action, request, region, account)) {
            if (!integrationAuthorizer.mayCallWithoutCallerIdentity(credentials, check.action(), check.resource(),
                    region, sourceArn, account, check.context())) {
                throw new AwsException("AccessDeniedException", "API Gateway may not call " + check.action()
                        + " on " + check.resource() + " for integration " + integration.getIntegrationId(), 403);
            }
        }
    }

    /**
     * The checks a service request needs, as the same request made directly does, in the service's IAM namespace
     * (CloudWatch's {@code monitoring} endpoint is {@code cloudwatch}): its action on each resource it names, read
     * from the request-resource table with the request's members as a JSON body and what they name found as the
     * service finds it, or on {@code *} when it names none or the table does not read it; {@code iam:PassRole} on
     * each role it passes; and the tagging action on what it creates, for the tags it carries ({@link RequestChecks}).
     * An operation checked by parts takes each part's action on what that part names.
     */
    private List<RequestChecks.Check> serviceChecks(String service, String action, JsonNode request, String region,
                                                    String account) {
        String namespace = catalog != null ? catalog.canonicalCredentialScope(service) : service;
        String operation = namespace + ":" + action;
        String partition = AwsRegions.partitionFor(region);
        StoredResourceArns stored = storedResourceArns(namespace);
        if (RequestResources.reads(operation) && !RequestResources.checkedByParts(operation)) {
            try {
                return RequestChecks.of(operation, request, partition, region, account, stored);
            } catch (IllegalArgumentException e) {
                throw new AwsException("AccessDeniedException", "API Gateway cannot authorize " + operation
                        + " for an integration: " + e.getMessage(), 403);
            }
        }
        List<RequestChecks.Check> checks = new ArrayList<>();
        if (RequestResources.checkedByParts(operation)) {
            for (RequestResources.Target target : RequestResources.targetsOfBody(operation, request, partition,
                    region, account, stored)) {
                target.resources().forEach(resource -> checks.add(
                        new RequestChecks.Check(target.action(), resource, Map.of())));
            }
        }
        // A request naming none of what it acts on is checked on *, as the enforcement filter checks it.
        if (checks.isEmpty()) {
            checks.add(new RequestChecks.Check(IamAuthorizedActions.actionFor(namespace, action), "*", Map.of()));
        }
        checks.addAll(RequestChecks.passedRoles(operation, request, partition, region, account, null));
        return checks;
    }

    /** The registered finder of the namespace's stored resources; null when there is none. */
    private StoredResourceArns storedResourceArns(String namespace) {
        if (storedResourceArns == null || storedResourceArns.isUnsatisfied()) {
            return null;
        }
        for (StoredResourceArns stored : storedResourceArns) {
            if (stored.namespace().equals(namespace)) {
                return stored;
            }
        }
        return null;
    }

    /**
     * Invoke an HTTP endpoint via HTTP_PROXY integration (passthrough, no VTL transformation).
     * Forwards the event JSON as an HTTP POST to the resolved integration URI and returns
     * the HTTP response status code and body as the IntegrationResult.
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
            URI target = URI.create(uri);
            HttpBackendResponse response = postToHttpEndpoint(target, eventJson, Map.of());
            return new IntegrationResult(response.statusCode(), response.body(), null);
        } catch (Exception e) {
            LOG.debugv("HTTP_PROXY integration call failed: {0}", e.getMessage());
            return new IntegrationResult(500, null, "HTTP_PROXY integration error: " + e.getMessage()
                    + " (" + uri + ")");
        }
    }

    /**
     * Invoke an HTTP endpoint via HTTP integration with VTL template transformation.
     * Applies requestTemplates to transform the event before forwarding, and
     * responseTemplates to transform the HTTP response before returning, and sends the
     * integration's {@code integration.request.header.*} and {@code integration.request.querystring.*}
     * mappings as the request's headers and query string.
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

        WebSocketRequestParameters.Mapped mapped = WebSocketRequestParameters.apply(
                integration.getRequestParameters(), readEvent(eventJson), stageVariables, valueResolver);

        // Apply request template transformation (Requirement 3.1)
        String transformedPayload = applyRequestTemplate(eventJson, effectiveRequestTemplates,
                integration.getTemplateSelectionExpression(), stageVariables);

        LOG.debugv("Forwarding transformed event to HTTP endpoint: {0}", uri);

        try {
            URI target = withQuery(URI.create(uri), mapped.querystring());
            HttpBackendResponse response = postToHttpEndpoint(target, transformedPayload, mapped.headers());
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
            return new IntegrationResult(500, null, "HTTP integration error: " + e.getMessage()
                    + " (" + uri + ")");
        }
    }

    /**
     * POSTs the payload as {@code application/json}, unless {@code mappedHeaders}, the integration's
     * {@code integration.request.header.*} mappings, set another Content-Type.
     */
    private HttpBackendResponse postToHttpEndpoint(URI target, String payload, Map<String, String> mappedHeaders)
            throws IOException, InterruptedException {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put(CONTENT_TYPE_HEADER, APPLICATION_JSON);
        headers.putAll(mappedHeaders);
        if (HTTP_SCHEME.equalsIgnoreCase(target.getScheme())) {
            return postToPinnedHttpEndpoint(target, payload, headers);
        }

        resolveNonMetadataTarget(target.getHost());
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(target)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        headers.forEach((name, value) -> {
            if (!CLIENT_OWNED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                request.header(name, value);
            }
        });
        HttpResponse<String> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new HttpBackendResponse(response.statusCode(), response.body());
    }

    /** The URI with the integration's {@code integration.request.querystring.*} mappings appended to its query. */
    private static URI withQuery(URI uri, Map<String, String> querystring) throws URISyntaxException {
        if (querystring.isEmpty()) {
            return uri;
        }
        StringBuilder query = new StringBuilder(uri.getRawQuery() != null ? uri.getRawQuery() : "");
        querystring.forEach((name, value) -> {
            if (!query.isEmpty()) {
                query.append('&');
            }
            query.append(URLEncoder.encode(name, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        return new URI(uri.getScheme() + "://" + uri.getRawAuthority()
                + (uri.getRawPath() != null ? uri.getRawPath() : "") + "?" + query
                + (uri.getRawFragment() != null ? "#" + uri.getRawFragment() : ""));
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
    private HttpBackendResponse postToPinnedHttpEndpoint(URI target, String payload, Map<String, String> headers)
            throws IOException {
        InetAddress[] targets = resolveNonMetadataTarget(target.getHost());
        Map<String, List<String>> requestHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.forEach((name, value) -> requestHeaders.put(name, List.of(value)));
        PinnedHttpClient.Response response = PinnedHttpClient.send(
                targets[0], target, "POST", null, requestHeaders,
                payload.getBytes(StandardCharsets.UTF_8), BACKEND_TIMEOUT);
        return new HttpBackendResponse(
                response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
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

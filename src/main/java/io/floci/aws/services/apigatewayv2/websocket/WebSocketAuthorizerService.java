package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AuthorizerPolicyEvaluator;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Service responsible for invoking and evaluating Lambda REQUEST authorizers
 * for WebSocket $connect routes.
 *
 * Extracted from WebSocketHandler to keep the handler thin (controller responsibility)
 * and make authorizer logic independently testable.
 */
@ApplicationScoped
public class WebSocketAuthorizerService {

    private static final Logger LOG = Logger.getLogger(WebSocketAuthorizerService.class);

    private final ApiGatewayV2Service apiGatewayV2Service;
    private final LambdaService lambdaService;
    private final WebSocketProxyEventBuilder proxyEventBuilder;
    private final ObjectMapper objectMapper;
    private final AuthorizerPolicyEvaluator authorizerPolicyEvaluator;
    private final ApiGatewayIntegrationAuthorizer integrationAuthorizer;

    @Inject
    public WebSocketAuthorizerService(ApiGatewayV2Service apiGatewayV2Service,
                                      LambdaService lambdaService,
                                      WebSocketProxyEventBuilder proxyEventBuilder,
                                      ObjectMapper objectMapper,
                                      AuthorizerPolicyEvaluator authorizerPolicyEvaluator,
                                      ApiGatewayIntegrationAuthorizer integrationAuthorizer) {
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.lambdaService = lambdaService;
        this.proxyEventBuilder = proxyEventBuilder;
        this.objectMapper = objectMapper;
        this.authorizerPolicyEvaluator = authorizerPolicyEvaluator;
        this.integrationAuthorizer = integrationAuthorizer;
    }

    public WebSocketAuthorizerService(ApiGatewayV2Service apiGatewayV2Service,
                                      LambdaService lambdaService,
                                      WebSocketProxyEventBuilder proxyEventBuilder,
                                      ObjectMapper objectMapper,
                                      AuthorizerPolicyEvaluator authorizerPolicyEvaluator) {
        this(apiGatewayV2Service, lambdaService, proxyEventBuilder, objectMapper, authorizerPolicyEvaluator, null);
    }

    /**
     * Result of authorizer evaluation.
     *
     * @param allowed            whether the connection is allowed
     * @param statusCode         HTTP status code to return if denied (403 for Deny, 500 for errors, 401 for missing
     *                           identity)
     * @param authorizer         what the connection's events carry as {@code requestContext.authorizer}: the
     *                           function's {@code principalId} and its {@code context}, each value as a string, as
     *                           AWS gives them. Null when no authorizer function ran
     * @param integrationLatency how long the authorizer function took, in milliseconds
     */
    public record AuthorizerResult(boolean allowed, int statusCode, Map<String, String> authorizer,
                                   long integrationLatency) {

        public static AuthorizerResult allow(Map<String, String> authorizer, long integrationLatency) {
            return new AuthorizerResult(true, 200, authorizer, integrationLatency);
        }

        public static AuthorizerResult deny() {
            return new AuthorizerResult(false, 403, null, 0);
        }

        public static AuthorizerResult unauthorized() {
            return new AuthorizerResult(false, 401, null, 0);
        }

        public static AuthorizerResult error() {
            return new AuthorizerResult(false, 500, null, 0);
        }
    }

    /**
     * Invoke the Lambda REQUEST authorizer for a $connect route.
     * Validates identity source values, invokes the authorizer Lambda,
     * and parses the policy document to determine Allow/Deny. {@code upgrade} is the upgrade request's connection: the
     * policy's condition keys come from it.
     *
     * @return AuthorizerResult indicating whether the connection is allowed
     */
    public AuthorizerResult invokeAndEvaluate(ConnectionInfo connection, String authorizerId,
                                              Map<String, List<String>> headers,
                                              Map<String, List<String>> queryParams,
                                              RequestConnection upgrade, Map<String, String> stageVariables) {
        String region = connection.getRegion();
        String apiId = connection.getApiId();
        // Fetch the authorizer model
        Authorizer authorizer = apiGatewayV2Service.getAuthorizer(region, apiId, authorizerId);

        if (!"REQUEST".equals(authorizer.getAuthorizerType())) {
            // Only REQUEST type authorizers are supported for WebSocket APIs
            LOG.debugv("Authorizer {0} is not REQUEST type (is {1}), allowing by default",
                    authorizerId, authorizer.getAuthorizerType());
            return AuthorizerResult.allow(null, 0);
        }

        // Validate identity source expressions
        List<String> identitySources = authorizer.getIdentitySource();
        if (identitySources != null && !identitySources.isEmpty()) {
            for (String expression : identitySources) {
                if (expression.startsWith("$request.header.")) {
                    String headerName = expression.substring("$request.header.".length());
                    if (!hasHeaderValue(headers, headerName)) {
                        LOG.debugv("Missing required identity source header: {0}", headerName);
                        return AuthorizerResult.unauthorized();
                    }
                } else if (expression.startsWith("$request.querystring.")) {
                    String paramName = expression.substring("$request.querystring.".length());
                    if (!hasQueryParamValue(queryParams, paramName)) {
                        LOG.debugv("Missing required identity source query param: {0}", paramName);
                        return AuthorizerResult.unauthorized();
                    }
                }
            }
        }

        // Build the authorizer event payload
        String authorizerEventJson = proxyEventBuilder.buildAuthorizerEvent(
                connection, headers, queryParams, stageVariables);

        // Extract the Lambda function name from the authorizer URI
        String functionName = extractFunctionNameFromUri(authorizer.getAuthorizerUri());
        if (functionName == null) {
            LOG.warnv("Cannot extract function name from authorizer URI: {0}",
                    authorizer.getAuthorizerUri());
            return AuthorizerResult.error();
        }

        // The authorizer is invoked either as API Gateway itself, decided by the function policy, or as the role
        // the authorizer names, decided by that role, as for an integration with or without credentialsArn
        String methodArn = proxyEventBuilder.buildMethodArn(region, apiId, connection.getStageName());
        if (!mayInvokeAuthorizer(authorizer.getAuthorizerUri(), functionName, region, apiId, authorizerId, methodArn,
                authorizer.getAuthorizerCredentialsArn())) {
            LOG.warnv("IAM enforcement refused the authorizer Lambda {0} for API {1}", functionName, apiId);
            return AuthorizerResult.error();
        }

        // Invoke the authorizer Lambda
        InvokeResult invokeResult;
        long started = System.nanoTime();
        try {
            invokeResult = lambdaService.invokeTarget(region, functionName,
                    authorizerEventJson.getBytes(), InvocationType.RequestResponse);
        } catch (Exception e) {
            LOG.warnv("Lambda authorizer invocation failed for API {0}: {1}", apiId, e.getMessage());
            return AuthorizerResult.error();
        }
        long integrationLatency = (System.nanoTime() - started) / 1_000_000;

        // Parse the policy document
        return parseAuthorizerResponse(invokeResult, apiId, methodArn, upgrade, integrationLatency);
    }

    /**
     * Parse the authorizer Lambda response and extract the policy decision.
     */
    private AuthorizerResult parseAuthorizerResponse(InvokeResult invokeResult, String apiId, String methodArn,
                                                     RequestConnection upgrade, long integrationLatency) {
        // Check for function error
        if (invokeResult.getFunctionError() != null) {
            LOG.warnv("Lambda authorizer returned function error for API {0}: {1}",
                    apiId, invokeResult.getFunctionError());
            return AuthorizerResult.error();
        }

        byte[] payload = invokeResult.getPayload();
        if (payload == null || payload.length == 0) {
            LOG.warnv("Lambda authorizer returned empty payload for API {0}", apiId);
            return AuthorizerResult.error();
        }

        try {
            JsonNode policy = objectMapper.readTree(payload);
            JsonNode policyDocument = policy.path("policyDocument");
            if (policyDocument.isMissingNode() || policyDocument.isNull()) {
                LOG.warnv("Authorizer response missing policyDocument for API {0}", apiId);
                return AuthorizerResult.error();
            }

            if (!authorizerPolicyEvaluator.permits(policyDocument, methodArn, upgrade)) {
                return AuthorizerResult.deny();
            }

            return AuthorizerResult.allow(authorizerContext(policy), integrationLatency);
        } catch (Exception e) {
            LOG.warnv("Failed to parse authorizer policy for API {0}: {1}", apiId, e.getMessage());
            return AuthorizerResult.error();
        }
    }

    /**
     * The function's {@code principalId} and {@code context}, which AWS keeps for the connection and gives each of its
     * events as {@code requestContext.authorizer}, every value as a string: a context value of {@code 5} reads
     * {@code "5"}, as AWS gives it. A context key named {@code principalId} does not replace the function's own.
     */
    private static Map<String, String> authorizerContext(JsonNode policy) {
        Map<String, String> authorizer = new LinkedHashMap<>();
        JsonNode principalId = policy.path("principalId");
        if (principalId.isValueNode() && !principalId.isNull()) {
            authorizer.put("principalId", JsonNodes.asText(principalId));
        }
        for (Map.Entry<String, JsonNode> entry : policy.path("context").properties()) {
            JsonNode value = entry.getValue();
            authorizer.putIfAbsent(entry.getKey(), value.isValueNode() ? JsonNodes.asText(value) : value.toString());
        }
        return authorizer;
    }

    /**
     * Check if a header value is present (case-insensitive header name lookup).
     */
    private boolean hasHeaderValue(Map<String, List<String>> headers, String headerName) {
        if (headers == null) return false;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(headerName)) {
                List<String> values = entry.getValue();
                return values != null && !values.isEmpty()
                        && values.get(0) != null && !values.get(0).isEmpty();
            }
        }
        return false;
    }

    /**
     * Check if a query parameter value is present.
     */
    private boolean hasQueryParamValue(Map<String, List<String>> queryParams, String paramName) {
        if (queryParams == null) return false;
        List<String> values = queryParams.get(paramName);
        return values != null && !values.isEmpty()
                && values.get(0) != null && !values.get(0).isEmpty();
    }

    /**
     * Whether API Gateway may invoke the authorizer function. An authorizer without {@code authorizerCredentialsArn},
     * or with the caller-passthrough value that names no role an authorizer can call as, is decided by the function
     * policy alone, and one with a role calls as it, which has to trust API Gateway and be allowed the invocation.
     * The source is the authorizer's own ARN
     * ({@code arn:aws:execute-api:<region>:<account>:<api-id>/authorizers/<id>}), which is what the API Gateway
     * guide has callers grant a Lambda authorizer, not the {@code $connect} route ARN the event reports as its
     * {@code methodArn}. The Region is the function's when its reference names one, since Lambda authorizes the
     * call in the Region it is invoked in. A refusal fails the authorizer, which refuses the upgrade, and the
     * function is not invoked.
     */
    private boolean mayInvokeAuthorizer(String authorizerUri, String functionName, String apiRegion, String apiId,
                                        String authorizerId, String methodArn, String credentialsArn) {
        if (integrationAuthorizer == null) {
            return true;
        }
        AwsArnUtils.Arn route = AwsArnUtils.parse(methodArn);
        String region = LambdaArnUtils.invokeRegion(functionName, apiRegion);
        String sourceArn = AwsArnUtils.Arn.of("execute-api", region, route.accountId(),
                apiId + "/authorizers/" + authorizerId).toString();
        String functionArn = LambdaArnUtils.functionArn(functionName, route.partition(), region, route.accountId());
        return integrationAuthorizer.mayInvokeFunction(credentialsArn, authorizerUri, functionArn, region, sourceArn,
                route.accountId(), null);
    }

    /**
     * Extract the Lambda function name from an authorizer URI.
     * Delegates to {@link LambdaArnUtils#extractFunctionReferenceFromUri(String)}.
     */
    private String extractFunctionNameFromUri(String uri) {
        return LambdaArnUtils.extractFunctionReferenceFromUri(uri);
    }
}

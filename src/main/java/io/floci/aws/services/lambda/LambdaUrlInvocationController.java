package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CookieHeaders;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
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
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Handles Lambda Function URL invocations.
 *
 * Supports host-based routing if possible, but also path-based routing:
 * /lambda-url/{urlId}/{proxy: .*}
 *
 * Requests run on virtual threads: an invocation waits for its function to finish, and that wait
 * must not hold one of the shared request workers.
 */
@Path("/lambda-url/{urlId}")
@Produces(MediaType.WILDCARD)
@Consumes(MediaType.WILDCARD)
@RunOnVirtualThread
public class LambdaUrlInvocationController {

    private static final Logger LOG = Logger.getLogger(LambdaUrlInvocationController.class);
    private static final int FUNCTION_ERROR_STATUS = 502;
    /** What Lambda answers an invocation its checks refuse, whatever the auth type. */
    private static final String FORBIDDEN_MESSAGE = "Forbidden. For troubleshooting Function URL authorization "
            + "issues, see: https://docs.aws.amazon.com/lambda/latest/dg/urls-auth.html";

    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final RequestContext requestContext;
    private final LambdaUrlAuthorizer urlAuthorizer;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public LambdaUrlInvocationController(LambdaService lambdaService, RegionResolver regionResolver,
                                         ObjectMapper objectMapper, RequestContext requestContext,
                                         LambdaUrlAuthorizer urlAuthorizer, CurrentVertxRequest currentVertxRequest) {
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.requestContext = requestContext;
        this.urlAuthorizer = urlAuthorizer;
        this.currentVertxRequest = currentVertxRequest;
    }

    @GET
    @Path("/{proxy: .*}")
    public Response handleGet(@PathParam("urlId") String urlId, @PathParam("proxy") String proxy,
                              @Context HttpHeaders headers, @Context UriInfo uriInfo) {
        return invoke("GET", urlId, proxy, headers, uriInfo, null);
    }

    @POST
    @Path("/{proxy: .*}")
    public Response handlePost(@PathParam("urlId") String urlId, @PathParam("proxy") String proxy,
                               @Context HttpHeaders headers, @Context UriInfo uriInfo, byte[] body) {
        return invoke("POST", urlId, proxy, headers, uriInfo, body);
    }

    @PUT
    @Path("/{proxy: .*}")
    public Response handlePut(@PathParam("urlId") String urlId, @PathParam("proxy") String proxy,
                              @Context HttpHeaders headers, @Context UriInfo uriInfo, byte[] body) {
        return invoke("PUT", urlId, proxy, headers, uriInfo, body);
    }

    @DELETE
    @Path("/{proxy: .*}")
    public Response handleDelete(@PathParam("urlId") String urlId, @PathParam("proxy") String proxy,
                                 @Context HttpHeaders headers, @Context UriInfo uriInfo,
                                 byte[] body) {
        return invoke("DELETE", urlId, proxy, headers, uriInfo, body);
    }

    @PATCH
    @Path("/{proxy: .*}")
    public Response handlePatch(@PathParam("urlId") String urlId, @PathParam("proxy") String proxy,
                                @Context HttpHeaders headers, @Context UriInfo uriInfo, byte[] body) {
        return invoke("PATCH", urlId, proxy, headers, uriInfo, body);
    }

    @OPTIONS
    @Path("/{proxy: .*}")
    public Response handleOptions(@PathParam("urlId") String urlId, @PathParam("proxy") String proxy,
                                  @Context HttpHeaders headers, @Context UriInfo uriInfo, byte[] body) {
        return invoke("OPTIONS", urlId, proxy, headers, uriInfo, body);
    }

    private Response invoke(String method, String urlId, String proxy, HttpHeaders headers, UriInfo uriInfo, byte[] body) {
        Object target = lambdaService.getTargetByUrlId(urlId);
        String functionName;
        String functionArn;
        String region;
        String accountId;
        LambdaUrlConfig urlConfig;

        if (target instanceof LambdaAlias alias) {
            functionName = alias.getFunctionName();
            functionArn = alias.getAliasArn();
            AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
            region = arn.region();
            accountId = arn.accountId();
            urlConfig = alias.getUrlConfig();
        } else if (target instanceof LambdaFunction fn) {
            functionName = fn.getFunctionName();
            functionArn = fn.getFunctionArn();
            AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
            region = arn.region();
            accountId = fn.getAccountId() != null ? fn.getAccountId() : arn.accountId();
            urlConfig = fn.getUrlConfig();
        } else {
            return Response.status(404).entity(jsonMessage("Function URL not found")).type(MediaType.APPLICATION_JSON).build();
        }

        requestContext.setAccountId(accountId);
        requestContext.applyRegion(region, regionResolver);

        LambdaUrlConfig.Cors cors = urlConfig != null ? urlConfig.getCors() : null;
        if (cors != null && "OPTIONS".equals(method)
                && headers.getHeaderString("Origin") != null
                && headers.getHeaderString("Access-Control-Request-Method") != null) {
            return withCors(Response.ok().build(), cors, headers);
        }
        LambdaUrlAuthorizer.Decision decision = urlAuthorizer.decide(urlConfig, headers, uriInfo);
        if (decision == LambdaUrlAuthorizer.Decision.SIGNED_FOR_ANOTHER_SERVICE) {
            return withCors(signedForAnotherService(), cors, headers);
        }
        if (decision != LambdaUrlAuthorizer.Decision.INVOKE) {
            return withCors(forbidden(), cors, headers);
        }

        String requestId = UUID.randomUUID().toString();
        String event = buildEvent(method, urlId, proxy, headers, uriInfo, body, requestId, region);

        LOG.infov("Lambda URL invocation: {0} {1} -> {2} (region: {3})", method, urlId, functionName, region);

        boolean streamed = urlConfig != null && "RESPONSE_STREAM".equals(urlConfig.getInvokeMode());
        try {
            if (streamed) {
                return withCors(invokeStreamed(functionArn, event.getBytes()), cors, headers);
            }
            return withCors(buildResponse(lambdaService.invokeArn(
                    functionArn, event.getBytes(), InvocationType.RequestResponse)), cors, headers);
        } catch (AwsException e) {
            return withCors(Response.status(e.getHttpStatus()).entity(e.getMessage()).build(), cors, headers);
        }
    }

    private static Response withCors(Response response, LambdaUrlConfig.Cors cors, HttpHeaders requestHeaders) {
        if (cors == null) {
            return response;
        }
        Response.ResponseBuilder builder = Response.fromResponse(response);
        boolean variesByOrigin = response.getStringHeaders().entrySet().stream()
                .filter(entry -> "Vary".equalsIgnoreCase(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream())
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::trim)
                .anyMatch(value -> "Origin".equalsIgnoreCase(value) || "*".equals(value));
        if (!variesByOrigin) {
            builder.header("Vary", "Origin");
        }
        String origin = requestHeaders.getHeaderString("Origin");
        String[] allowedOrigins = cors.getAllowOrigins();
        if (origin == null || allowedOrigins == null) {
            return builder.build();
        }
        boolean wildcard = List.of(allowedOrigins).contains("*");
        if (!wildcard && Arrays.stream(allowedOrigins).noneMatch(origin::equalsIgnoreCase)) {
            return builder.build();
        }

        builder.header("Access-Control-Allow-Origin", wildcard ? "*" : origin);
        if (cors.getAllowMethods() != null && cors.getAllowMethods().length > 0) {
            builder.header("Access-Control-Allow-Methods", String.join(", ", cors.getAllowMethods()));
        }
        if (cors.getAllowHeaders() != null && cors.getAllowHeaders().length > 0) {
            builder.header("Access-Control-Allow-Headers", String.join(", ", cors.getAllowHeaders()));
        }
        if (cors.getExposeHeaders() != null && cors.getExposeHeaders().length > 0) {
            builder.header("Access-Control-Expose-Headers", String.join(", ", cors.getExposeHeaders()));
        }
        if (cors.isAllowCredentials()) {
            builder.header("Access-Control-Allow-Credentials", "true");
        }
        if (cors.getMaxAge() != null) {
            builder.header("Access-Control-Max-Age", cors.getMaxAge());
        }
        return builder.build();
    }

    /**
     * Runs the invocation on its own thread and answers as soon as the head of the streamed response
     * is known, so the body reaches the caller as the function writes it. A function that fails or
     * returns before it streams anything is answered as a buffered response.
     */
    private Response invokeStreamed(String functionArn, byte[] event) {
        LambdaUrlResponseStream stream = new LambdaUrlResponseStream(objectMapper);
        CompletableFuture<InvokeResult> invocation = new CompletableFuture<>();
        Thread.ofVirtual().name("lambda-url-stream").start(() -> {
            try {
                invocation.complete(lambdaService.invokeArnStreaming(functionArn, event, stream));
            } catch (RuntimeException e) {
                invocation.completeExceptionally(e);
            } finally {
                stream.end();
            }
        });
        CompletableFuture.anyOf(stream.head(), invocation).handle((ignored, e) -> null).join();

        if (!stream.head().isDone()) {
            try {
                return buildResponse(invocation.join());
            } catch (CompletionException e) {
                if (e.getCause() instanceof AwsException aws) {
                    throw aws;
                }
                throw e;
            }
        }
        LambdaUrlResponseStream.Head head;
        try {
            head = stream.head().join();
        } catch (CompletionException e) {
            LOG.warnv("Streamed response of {0} has an unreadable prelude: {1}", functionArn, e.getMessage());
            return Response.status(FUNCTION_ERROR_STATUS).build();
        }
        Response.ResponseBuilder builder;
        if (head.prelude() == null) {
            builder = Response.ok().type(head.contentType() != null ? head.contentType() : MediaType.APPLICATION_OCTET_STREAM);
        } else {
            builder = Response.status(JsonNodes.asInt(head.prelude().path("statusCode"), 200));
            applyHeadersAndCookies(builder, head.prelude());
        }
        return builder.entity(stream.body()).build();
    }

    private static void applyHeadersAndCookies(Response.ResponseBuilder builder, JsonNode response) {
        response.path("headers").properties().iterator().forEachRemaining(e -> builder.header(e.getKey(), JsonNodes.asText(e.getValue())));
        JsonNode cookies = response.path("cookies");
        if (cookies.isArray()) {
            cookies.forEach(cookie -> builder.header("Set-Cookie", JsonNodes.asText(cookie)));
        }
    }

    /**
     * The address the request was made from, as {@link RequestSourceAddress} reads it: with TLS on, the client
     * Floci's TLS proxy accepted rather than the loopback end of the proxy's own connection. A client's
     * {@code X-Forwarded-For} header doesn't change it. Loopback off a request, or when the connection names none.
     */
    private String sourceIp() {
        String address = RequestSourceAddress.ofCurrent(currentVertxRequest);
        return address != null ? address : "127.0.0.1";
    }

    private String buildEvent(String method, String urlId, String proxy, HttpHeaders headers, UriInfo uriInfo, byte[] body, String requestId, String region) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("version", "2.0");
        root.put("routeKey", "$default");
        String rawPath = "/" + (proxy != null ? proxy : "");
        root.put("rawPath", rawPath);
        root.put("rawQueryString", uriInfo.getRequestUri().getRawQuery() != null ? uriInfo.getRequestUri().getRawQuery() : "");

        List<String> cookies = CookieHeaders.cookiePairs(headers.getRequestHeaders());
        if (!cookies.isEmpty()) {
            ArrayNode cookiesNode = root.putArray("cookies");
            cookies.forEach(cookiesNode::add);
        }

        ObjectNode headersNode = root.putObject("headers");
        headers.getRequestHeaders().forEach((k, v) -> headersNode.put(k.toLowerCase(), String.join(",", v)));

        ObjectNode queryParams = root.putObject("queryStringParameters");
        uriInfo.getQueryParameters().forEach((k, v) -> queryParams.put(k, String.join(",", v)));

        ObjectNode ctx = root.putObject("requestContext");
        ctx.put("accountId", regionResolver.getAccountId());
        ctx.put("apiId", urlId);
        ctx.put("domainName", urlId + ".lambda-url." + region + ".localhost");
        ctx.put("domainPrefix", urlId);
        ctx.put("requestId", requestId);
        ctx.put("routeKey", "$default");
        ctx.put("stage", "$default");
        ctx.put("time", DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH)
                .withZone(ZoneOffset.UTC).format(Instant.now()));
        ctx.put("timeEpoch", System.currentTimeMillis());

        ObjectNode httpNode = ctx.putObject("http");
        httpNode.put("method", method);
        httpNode.put("path", rawPath);
        httpNode.put("protocol", "HTTP/1.1");
        httpNode.put("sourceIp", sourceIp());
        httpNode.put("userAgent", headers.getHeaderString("user-agent"));

        if (body != null && body.length > 0) {
            if (isTextMediaType(headers.getHeaderString(HttpHeaders.CONTENT_TYPE))) {
                root.put("body", new String(body, StandardCharsets.UTF_8));
                root.put("isBase64Encoded", false);
            } else {
                root.put("body", Base64.getEncoder().encodeToString(body));
                root.put("isBase64Encoded", true);
            }
        } else {
            root.putNull("body");
            root.put("isBase64Encoded", false);
        }

        return root.toString();
    }

    /**
     * Mirrors how AWS decides isBase64Encoded for Function URL / API Gateway proxy
     * integration requests: it is driven by the Content-Type header, not by whether
     * the raw bytes happen to be valid UTF-8. Same content-type allowlist already used
     * for the equivalent ALB-Lambda integration in ElbV2DataPlane, normalized to
     * lowercase first since media types are case-insensitive.
     */
    private boolean isTextMediaType(String contentType) {
        String normalized = contentType == null ? null : contentType.toLowerCase(Locale.ROOT);
        return normalized == null || normalized.startsWith("text/") || normalized.contains("json")
                || normalized.contains("xml") || normalized.contains("form");
    }

    private Response buildResponse(InvokeResult result) {
        if (result.getFunctionError() != null) {
            return buildFunctionErrorResponse(result);
        }
        if (result.getPayload() == null || result.getPayload().length == 0) {
            return Response.status(result.getStatusCode()).build();
        }
        try {
            JsonNode node = objectMapper.readTree(result.getPayload());
            if (node.isObject() && node.has("statusCode")) {
                int status = JsonNodes.asInt(node.get("statusCode"), 0);
                Response.ResponseBuilder builder = Response.status(status);
                applyHeadersAndCookies(builder, node);
                if (node.has("body")) {
                    String body = JsonNodes.asText(node.get("body"));
                    boolean isBase64 = JsonNodes.asBoolean(node.path("isBase64Encoded"), false);
                    byte[] bytes = isBase64 ? Base64.getDecoder().decode(body) : body.getBytes(StandardCharsets.UTF_8);
                    builder.entity(bytes);
                }
                return builder.build();
            } else {
                return Response.ok(result.getPayload()).type(MediaType.APPLICATION_JSON).build();
            }
        } catch (Exception e) {
            return Response.ok(result.getPayload()).build();
        }
    }

    /**
     * Real Function URLs never surface the raw invocation error payload (stack traces,
     * error types, internal fields) to the caller. A raw error payload has no "body"
     * field, so, matching ApiGatewayController's Lambda proxy integration, the response
     * carries the 502 status with no entity at all.
     */
    private Response buildFunctionErrorResponse(InvokeResult result) {
        return Response.status(FUNCTION_ERROR_STATUS).build();
    }

    /**
     * Lambda's answer to an invocation its checks refuse: "users get a 403 Forbidden error code when they try to
     * invoke your function URL".
     */
    private Response forbidden() {
        return Response.status(403).type(MediaType.APPLICATION_JSON)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .entity(objectMapper.createObjectNode().put("Message", FORBIDDEN_MESSAGE).toString())
                .build();
    }

    /**
     * Lambda's answer to a request that is signed for another service, down to the space that ends its message. The
     * message is the one the IAM user guide gives:
     * https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_sigv-troubleshooting.html
     */
    private Response signedForAnotherService() {
        return Response.status(403).type(MediaType.APPLICATION_JSON)
                .header("x-amzn-ErrorType", "InvalidSignatureException")
                .entity(jsonMessage("Credential should be scoped to correct service: '"
                        + String.join("' or '", urlAuthorizer.signingNames()) + "'. "))
                .build();
    }

    private String jsonMessage(String message) {
        return objectMapper.createObjectNode().put("message", message).toString();
    }
}

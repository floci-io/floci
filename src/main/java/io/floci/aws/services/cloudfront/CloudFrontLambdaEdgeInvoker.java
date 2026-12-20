package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Runs a Lambda@Edge function associated with a cache behavior's viewer-request event. The function
 * gets the CloudFront event for the viewer request and returns either the request to carry on with,
 * possibly edited, or a response for CloudFront to send the viewer.
 */
@ApplicationScoped
public class CloudFrontLambdaEdgeInvoker {

    private static final Logger LOG = Logger.getLogger(CloudFrontLambdaEdgeInvoker.class);
    static final String EXECUTION_ERROR = "The Lambda function associated with the CloudFront distribution failed.";
    static final String VALIDATION_ERROR =
            "The Lambda function associated with the CloudFront distribution returned an invalid response.";
    private static final int MAX_URI_AND_QUERY_LENGTH = 8192;
    private static final Set<String> DISALLOWED_HEADERS = Set.of(
            "client-cert",
            "client-cert-chain",
            "cloudfront-viewer-cert-pem",
            "connection",
            "expect",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "proxy-connection",
            "trailer",
            "upgrade",
            "x-accel-buffering",
            "x-accel-charset",
            "x-accel-limit-rate",
            "x-accel-redirect",
            "x-amzn-auth",
            "x-amzn-cf-billing",
            "x-amzn-cf-id",
            "x-amzn-cf-xff",
            "x-amzn-errortype",
            "x-amzn-fle-profile",
            "x-amzn-header-count",
            "x-amzn-header-order",
            "x-amzn-lambda-integration-tag",
            "x-amzn-requestid",
            "x-cache",
            "x-forwarded-proto",
            "x-real-ip");
    private static final Set<String> READ_ONLY_VIEWER_REQUEST_HEADERS =
            Set.of("cdn-loop", "content-length", "host", "transfer-encoding", "via", "cloudfront-viewer-country");
    private static final int MAX_GENERATED_VIEWER_RESPONSE_BYTES = 40 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final LambdaService lambdaService;
    private final ObjectMapper objectMapper;

    @Inject
    public CloudFrontLambdaEdgeInvoker(LambdaService lambdaService, ObjectMapper objectMapper) {
        this.lambdaService = lambdaService;
        this.objectMapper = objectMapper;
    }

    CloudFrontViewerRequestResult viewerRequest(String functionArn, Distribution distribution, String viewerHost,
                                                CloudFrontViewerRequestResult.Request request) {
        if (!sameAccount(functionArn, distribution.getArn())) {
            LOG.warnv("Lambda@Edge function {0} is not in the account of distribution {1}",
                    functionArn, distribution.getId());
            return CloudFrontViewerRequestResult.error(503, EXECUTION_ERROR);
        }
        ObjectNode event = viewerRequestEvent(distribution, viewerHost, request);
        byte[] eventPayload = objectMapper.writeValueAsBytes(event);
        InvokeResult result;
        try {
            result = lambdaService.invokeArn(functionArn, eventPayload, InvocationType.RequestResponse);
        } catch (AwsException e) {
            LOG.warnv("Lambda@Edge function {0} of distribution {1} could not be invoked: {2}",
                    functionArn, distribution.getId(), e.getMessage());
            return CloudFrontViewerRequestResult.error(503, EXECUTION_ERROR);
        }
        if (result.isTimedOut() || (result.getFunctionError() != null && !result.getFunctionError().isBlank())) {
            LOG.warnv("Lambda@Edge function {0} of distribution {1} failed: {2}", functionArn, distribution.getId(),
                    result.getPayload() == null ? "" : new String(result.getPayload(), StandardCharsets.UTF_8));
            return CloudFrontViewerRequestResult.error(503, EXECUTION_ERROR);
        }
        JsonNode eventHeaders = event.path("Records").get(0).path("cf").path("request").path("headers");
        CloudFrontViewerRequestResult parsed = parseResult(result.getPayload(), request, eventHeaders);
        if (parsed == null) {
            LOG.warnv("Lambda@Edge function {0} of distribution {1} returned an invalid result",
                    functionArn, distribution.getId());
            return CloudFrontViewerRequestResult.error(502, VALIDATION_ERROR);
        }
        return parsed;
    }

    private static boolean sameAccount(String functionArn, String distributionArn) {
        try {
            return AwsArnUtils.parse(functionArn).accountId().equals(AwsArnUtils.parse(distributionArn).accountId());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private ObjectNode viewerRequestEvent(Distribution distribution, String viewerHost,
                                          CloudFrontViewerRequestResult.Request request) {
        CloudFrontOriginRequestBuilder.ViewerRequest viewer = request.viewer();
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode cf = root.putArray("Records").addObject().putObject("cf");
        ObjectNode config = cf.putObject("config");
        config.put("distributionDomainName", distribution.getDomainName());
        config.put("distributionId", distribution.getId());
        config.put("eventType", "viewer-request");
        config.put("requestId", requestId());
        ObjectNode eventRequest = cf.putObject("request");
        if (viewer.clientAddress() != null) {
            eventRequest.put("clientIp", viewer.clientAddress());
        }
        ObjectNode headers = eventRequest.putObject("headers");
        for (CloudFrontOriginRequestBuilder.Header header : viewer.headers()) {
            if (!isDisallowedHeader(header.name())) {
                addEventHeader(headers, header.name(), header.value());
            }
        }
        // An HTTP/2 viewer names the host in :authority, which CloudFront hands the function as host.
        if (!headers.has("host") && viewerHost != null) {
            addEventHeader(headers, "Host", viewerHost);
        }
        eventRequest.put("method", viewer.method());
        eventRequest.put("querystring", viewer.rawQuery() == null ? "" : viewer.rawQuery());
        eventRequest.put("uri", request.uri());
        return root;
    }

    private static void addEventHeader(ObjectNode headers, String name, String value) {
        String key = name.toLowerCase(Locale.ROOT);
        JsonNode existing = headers.get(key);
        ArrayNode values = existing instanceof ArrayNode array ? array : headers.putArray(key);
        values.addObject().put("key", name).put("value", value);
    }

    private static String requestId() {
        byte[] bytes = new byte[42];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().encodeToString(bytes);
    }

    private static boolean isDisallowedHeader(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        return DISALLOWED_HEADERS.contains(key)
                || key.startsWith("x-amz-cf-")
                || key.startsWith("x-edge-");
    }

    private CloudFrontViewerRequestResult parseResult(byte[] payload,
                                                      CloudFrontViewerRequestResult.Request original,
                                                      JsonNode eventHeaders) {
        if (payload == null) {
            return null;
        }
        JsonNode result;
        try {
            result = objectMapper.readTree(payload);
        } catch (RuntimeException e) {
            return null;
        }
        if (result == null || !result.isObject()) {
            return null;
        }
        if (result.has("status")) {
            return generatedResponse(result);
        }
        if (result.has("uri") || result.has("method") || result.has("headers") || result.has("querystring")
                || result.has("clientIp") || result.has("body")) {
            return editedRequest(result, original, eventHeaders);
        }
        return null;
    }

    private static CloudFrontViewerRequestResult generatedResponse(JsonNode result) {
        JsonNode statusNode = result.get("status");
        if (statusNode == null || !statusNode.isString()) {
            return null;
        }
        int status;
        try {
            status = Integer.parseInt(statusNode.asString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
        if (status < 200 || status > 599) {
            return null;
        }
        JsonNode statusDescription = result.get("statusDescription");
        if (statusDescription != null && !statusDescription.isString()) {
            return null;
        }
        JsonNode bodyEncoding = result.get("bodyEncoding");
        if (bodyEncoding != null && !bodyEncoding.isString()) {
            return null;
        }
        String encoding = bodyEncoding == null ? "text" : bodyEncoding.asString();
        if (!"text".equals(encoding) && !"base64".equals(encoding)) {
            return null;
        }
        String bodyText = "";
        JsonNode bodyNode = result.get("body");
        if (bodyNode != null) {
            if (!bodyNode.isString()) {
                return null;
            }
            bodyText = bodyNode.asString();
        }
        if (status == 204 && !bodyText.isEmpty()) {
            return null;
        }
        byte[] body;
        if ("base64".equals(encoding)) {
            try {
                body = Base64.getDecoder().decode(bodyText);
            } catch (IllegalArgumentException e) {
                return null;
            }
        } else {
            body = bodyText.getBytes(StandardCharsets.UTF_8);
        }
        Map<String, List<String>> headers = new LinkedHashMap<>();
        long size = body.length;
        JsonNode responseHeaders = result.get("headers");
        if (responseHeaders != null) {
            List<CloudFrontOriginRequestBuilder.Header> parsed = parseHeaders(responseHeaders);
            if (parsed == null) {
                return null;
            }
            for (CloudFrontOriginRequestBuilder.Header header : parsed) {
                headers.computeIfAbsent(header.name(), ignored -> new ArrayList<>()).add(header.value());
                size += header.name().getBytes(StandardCharsets.UTF_8).length
                        + header.value().getBytes(StandardCharsets.UTF_8).length;
            }
        }
        if (size > MAX_GENERATED_VIEWER_RESPONSE_BYTES) {
            return null;
        }
        return CloudFrontViewerRequestResult.respond(
                new CloudFrontViewerRequestResult.Generated(status, headers, body));
    }

    private static List<CloudFrontOriginRequestBuilder.Header> parseHeaders(JsonNode headersNode) {
        if (headersNode == null || !headersNode.isObject()) {
            return null;
        }
        List<CloudFrontOriginRequestBuilder.Header> headers = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : headersNode.properties()) {
            JsonNode valuesNode = entry.getValue();
            if (!valuesNode.isArray()) {
                return null;
            }
            for (JsonNode field : valuesNode) {
                if (!field.isObject()) {
                    return null;
                }
                JsonNode valueNode = field.get("value");
                if (valueNode == null || !valueNode.isString()) {
                    return null;
                }
                JsonNode keyNode = field.get("key");
                if (keyNode != null && !keyNode.isString()) {
                    return null;
                }
                String name = keyNode == null ? entry.getKey() : keyNode.asString();
                if (name.isBlank() || isDisallowedHeader(name)) {
                    return null;
                }
                headers.add(new CloudFrontOriginRequestBuilder.Header(name, valueNode.asString()));
            }
        }
        return headers;
    }

    private static CloudFrontViewerRequestResult editedRequest(JsonNode result,
                                                               CloudFrontViewerRequestResult.Request original,
                                                               JsonNode eventHeaders) {
        CloudFrontOriginRequestBuilder.ViewerRequest viewer = original.viewer();
        String uri = original.uri();
        if (result.has("uri")) {
            JsonNode uriNode = result.get("uri");
            if (!uriNode.isString()) {
                return null;
            }
            uri = uriNode.asString();
        }
        if (!uri.startsWith("/")) {
            return null;
        }
        try {
            CloudFrontServingController.decodedViewerPath(uri);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String query = viewer.rawQuery();
        if (result.has("querystring")) {
            JsonNode queryNode = result.get("querystring");
            if (!queryNode.isString()) {
                return null;
            }
            query = queryNode.asString();
        }
        if (!validQueryString(query)
                || uri.length() + (query == null || query.isEmpty() ? 0 : query.length() + 1)
                >= MAX_URI_AND_QUERY_LENGTH) {
            return null;
        }
        if (result.has("method")) {
            JsonNode methodNode = result.get("method");
            if (!methodNode.isString() || !viewer.method().equals(methodNode.asString())) {
                return null;
            }
        }
        if (result.has("clientIp")) {
            JsonNode clientIpNode = result.get("clientIp");
            if (!clientIpNode.isString() || viewer.clientAddress() == null
                    || !viewer.clientAddress().equals(clientIpNode.asString())) {
                return null;
            }
        }
        if (result.has("body") && !validRequestBody(result.get("body"))) {
            return null;
        }
        List<CloudFrontOriginRequestBuilder.Header> headers = viewer.headers();
        if (result.has("headers")) {
            List<CloudFrontOriginRequestBuilder.Header> parsed = parseHeaders(result.get("headers"));
            if (parsed == null || !readOnlyHeadersUnchanged(eventHeaders, parsed)) {
                return null;
            }
            headers = parsed;
        }
        return CloudFrontViewerRequestResult.forward(new CloudFrontViewerRequestResult.Request(uri,
                new CloudFrontOriginRequestBuilder.ViewerRequest(viewer.method(), headers,
                        query == null || query.isEmpty() ? null : query, viewer.clientAddress(),
                        viewer.clientPort(), viewer.scheme(), viewer.httpVersion())));
    }

    private static boolean validQueryString(String query) {
        if (query == null) {
            return true;
        }
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c == ' ' || c == '#' || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validRequestBody(JsonNode body) {
        if (body == null || !body.isObject()) {
            return false;
        }
        JsonNode action = body.get("action");
        if (action != null && (!action.isString()
                || (!"read-only".equals(action.asString()) && !"replace".equals(action.asString())))) {
            return false;
        }
        JsonNode encoding = body.get("encoding");
        if (encoding != null && (!encoding.isString()
                || (!"base64".equals(encoding.asString()) && !"text".equals(encoding.asString())))) {
            return false;
        }
        JsonNode data = body.get("data");
        if (data != null && !data.isString()) {
            return false;
        }
        JsonNode inputTruncated = body.get("inputTruncated");
        return inputTruncated == null || inputTruncated.isBoolean();
    }

    private static boolean readOnlyHeadersUnchanged(JsonNode eventHeaders,
                                                    List<CloudFrontOriginRequestBuilder.Header> returned) {
        Map<String, List<String>> originalValues = headerValues(eventHeaders);
        Map<String, List<String>> returnedValues = new HashMap<>();
        for (CloudFrontOriginRequestBuilder.Header header : returned) {
            returnedValues.computeIfAbsent(header.name().toLowerCase(Locale.ROOT), ignored -> new ArrayList<>())
                    .add(header.value());
        }
        for (String name : READ_ONLY_VIEWER_REQUEST_HEADERS) {
            if (!Objects.equals(originalValues.getOrDefault(name, List.of()),
                    returnedValues.getOrDefault(name, List.of()))) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, List<String>> headerValues(JsonNode eventHeaders) {
        Map<String, List<String>> values = new HashMap<>();
        if (eventHeaders == null || !eventHeaders.isObject()) {
            return values;
        }
        for (Map.Entry<String, JsonNode> entry : eventHeaders.properties()) {
            List<String> list = new ArrayList<>();
            JsonNode entries = entry.getValue();
            if (entries.isArray()) {
                for (JsonNode field : entries) {
                    JsonNode value = field.get("value");
                    if (value != null && value.isString()) {
                        list.add(value.asString());
                    }
                }
            }
            values.put(entry.getKey().toLowerCase(Locale.ROOT), list);
        }
        return values;
    }
}

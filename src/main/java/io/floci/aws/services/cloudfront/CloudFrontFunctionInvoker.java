package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.Distribution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Runs the CloudFront Functions a cache behavior associates with the viewer-request and
 * viewer-response events, with the event object and return values of the {@code cloudfront-js}
 * runtimes: headers, query string and cookies as objects of {@code value} and {@code multiValue}.
 */
@ApplicationScoped
public class CloudFrontFunctionInvoker {

    private static final Logger LOG = Logger.getLogger(CloudFrontFunctionInvoker.class);
    static final String EXECUTION_ERROR = "The CloudFront function associated with the CloudFront distribution failed.";
    static final String VALIDATION_ERROR =
            "The CloudFront function associated with the CloudFront distribution returned an invalid result.";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<String> REQUEST_FIELDS =
            Set.of("method", "uri", "querystring", "headers", "cookies");
    private static final Set<String> RESPONSE_FIELDS =
            Set.of("statusCode", "statusDescription", "headers", "cookies", "body");
    private static final Set<String> BODY_FIELDS = Set.of("encoding", "data");
    private static final Set<String> FIELD_PROPERTIES = Set.of("value", "multiValue");
    private static final Set<String> COOKIE_FIELD_PROPERTIES = Set.of("value", "multiValue", "attributes");
    private static final Set<String> FIELD_ENTRY_PROPERTIES = Set.of("value");
    private static final Set<String> COOKIE_ENTRY_PROPERTIES = Set.of("value", "attributes");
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
    private static final Set<String> READ_ONLY_VIEWER_RESPONSE_HEADERS = Set.of("warning", "via");

    private final CloudFrontService service;
    private final CloudFrontFunctionsRuntime runtime;
    private final ObjectMapper objectMapper;
    private final RequestContext requestContext;

    @Inject
    public CloudFrontFunctionInvoker(CloudFrontService service, CloudFrontFunctionsRuntime runtime,
                                     ObjectMapper objectMapper, RequestContext requestContext) {
        this.service = service;
        this.runtime = runtime;
        this.objectMapper = objectMapper;
        this.requestContext = requestContext;
    }

    /** The status and headers a viewer-response function leaves the response with, or the error to answer instead. */
    record ViewerResponse(int status, Map<String, List<String>> headers,
                          byte[] body, CloudFrontViewerRequestResult.Generated error) {
        static ViewerResponse failed(int status, String message) {
            return new ViewerResponse(status, Map.of(), null,
                    CloudFrontViewerRequestResult.error(status, message).response());
        }
    }

    private record FieldValue(String value, String attributes) {
    }

    private static final class InvalidResultException extends RuntimeException {
        InvalidResultException(String message) {
            super(message);
        }
    }

    CloudFrontViewerRequestResult viewerRequest(String functionArn, Distribution distribution, String viewerHost,
                                                CloudFrontViewerRequestResult.Request request, String requestId) {
        ObjectNode event = event("viewer-request", distribution, viewerHost, request, requestId);
        JsonNode result;
        try {
            result = run(functionArn, distribution, event);
        } catch (CloudFrontFunctionException e) {
            LOG.warnv("CloudFront function {0} of distribution {1} failed: {2}",
                    functionArn, distribution.getId(), e.getMessage());
            return CloudFrontViewerRequestResult.error(503, EXECUTION_ERROR);
        }
        try {
            if (!result.isObject()) {
                throw new InvalidResultException("the result is not an object");
            }
            if (result.has("statusCode")) {
                return CloudFrontViewerRequestResult.respond(generatedResponse(result));
            }
            return CloudFrontViewerRequestResult.forward(editedRequest(result, event.get("request"), request));
        } catch (InvalidResultException e) {
            LOG.warnv("CloudFront function {0} of distribution {1} returned an invalid result: {2}",
                    functionArn, distribution.getId(), e.getMessage());
            return CloudFrontViewerRequestResult.error(502, VALIDATION_ERROR);
        }
    }

    ViewerResponse viewerResponse(String functionArn, Distribution distribution, String viewerHost,
                                  CloudFrontViewerRequestResult.Request request, int status,
                                  Map<String, List<String>> headers, String requestId) {
        ObjectNode event = event("viewer-response", distribution, viewerHost, request, requestId);
        ObjectNode response = event.putObject("response");
        response.put("statusCode", status);
        response.put("statusDescription", "");
        ObjectNode eventHeaders = response.putObject("headers");
        ObjectNode cookies = response.putObject("cookies");
        headers.forEach((name, values) -> {
            if ("set-cookie".equalsIgnoreCase(name)) {
                values.forEach(value -> addSetCookie(cookies, value));
            } else if (!isDisallowedHeader(name)) {
                values.forEach(value -> addValue(eventHeaders, name.toLowerCase(Locale.ROOT), value));
            }
        });
        JsonNode result;
        try {
            result = run(functionArn, distribution, event);
        } catch (CloudFrontFunctionException e) {
            LOG.warnv("CloudFront function {0} of distribution {1} failed: {2}",
                    functionArn, distribution.getId(), e.getMessage());
            return ViewerResponse.failed(503, EXECUTION_ERROR);
        }
        try {
            if (!result.isObject()) {
                throw new InvalidResultException("the result is not an object");
            }
            requireOnlyFields(result, RESPONSE_FIELDS, "response");
            Integer edited = statusCode(result.get("statusCode"));
            if (edited == null) {
                throw new InvalidResultException(
                        "response.statusCode is missing or not an integer between 200 and 599");
            }
            validateOptionalString(result, "statusDescription", "response.statusDescription");
            byte[] body = result.has("body") ? responseBody(result.get("body")) : null;
            return new ViewerResponse(edited, responseHeaders(result, event.get("response")), body, null);
        } catch (InvalidResultException e) {
            LOG.warnv("CloudFront function {0} of distribution {1} returned an invalid result: {2}",
                    functionArn, distribution.getId(), e.getMessage());
            return ViewerResponse.failed(502, VALIDATION_ERROR);
        }
    }

    private JsonNode run(String functionArn, Distribution distribution, ObjectNode event) {
        AwsArnUtils.Arn distributionArn;
        try {
            distributionArn = AwsArnUtils.parse(distribution.getArn());
        } catch (IllegalArgumentException e) {
            throw new CloudFrontFunctionException("distribution has no valid ARN: " + distribution.getId());
        }
        if (!isFunctionOfAccount(functionArn, distributionArn)) {
            throw new CloudFrontFunctionException(
                    "not a CloudFront function of the distribution's account: " + functionArn);
        }
        if (!runtime.isEnabled()) {
            throw new CloudFrontFunctionException("the CloudFront Functions runtime is disabled");
        }
        String code;
        try {
            String name = functionName(functionArn);
            code = functionCode(requestContext.asAccount(distributionArn.accountId(),
                    () -> service.describeFunction(name, "LIVE")));
        } catch (AwsException e) {
            throw new CloudFrontFunctionException("no published function for " + functionArn);
        }
        try {
            return runtime.run(code, event);
        } catch (AwsException e) {
            throw new CloudFrontFunctionException(e.getMessage());
        }
    }

    private static boolean isFunctionOfAccount(String functionArn, AwsArnUtils.Arn distributionArn) {
        if (!AwsArnUtils.isArnFor(functionArn, "cloudfront", "function")) {
            return false;
        }
        try {
            AwsArnUtils.Arn function = AwsArnUtils.parse(functionArn);
            return function.partition().equals(distributionArn.partition())
                    && function.accountId().equals(distributionArn.accountId());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String functionName(String functionArn) {
        try {
            return AwsArnUtils.parse(functionArn).resourceId();
        } catch (IllegalArgumentException e) {
            throw new CloudFrontFunctionException("not a function ARN: " + functionArn);
        }
    }

    private static String functionCode(CloudFrontFunction function) {
        String encoded = function.getFunctionCode();
        if (encoded == null || encoded.isBlank()) {
            return "";
        }
        try {
            return new String(Base64.getMimeDecoder().decode(encoded.trim()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return encoded;
        }
    }

    private ObjectNode event(String eventType, Distribution distribution, String viewerHost,
                             CloudFrontViewerRequestResult.Request request, String requestId) {
        CloudFrontOriginRequestBuilder.ViewerRequest viewer = request.viewer();
        ObjectNode event = objectMapper.createObjectNode();
        event.put("version", "1.0");
        ObjectNode context = event.putObject("context");
        if (distribution.getConfig() != null
                && "tenant-only".equals(distribution.getConfig().getConnectionMode())) {
            context.put("endpoint", distribution.getDomainName());
        } else {
            context.put("distributionDomainName", distribution.getDomainName());
        }
        context.put("distributionId", distribution.getId());
        context.put("eventType", eventType);
        context.put("requestId", requestId);
        ObjectNode viewerNode = event.putObject("viewer");
        if (viewer.clientAddress() != null) {
            viewerNode.put("ip", viewer.clientAddress());
        }
        ObjectNode eventRequest = event.putObject("request");
        eventRequest.put("method", viewer.method());
        eventRequest.put("uri", request.uri());
        ObjectNode query = eventRequest.putObject("querystring");
        if (viewer.rawQuery() != null) {
            for (String pair : viewer.rawQuery().split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                addValue(query, decode(eq >= 0 ? pair.substring(0, eq) : pair), eq >= 0 ? decode(pair.substring(eq + 1)) : "");
            }
        }
        ObjectNode headers = eventRequest.putObject("headers");
        ObjectNode cookies = eventRequest.putObject("cookies");
        for (CloudFrontOriginRequestBuilder.Header header : viewer.headers()) {
            String name = header.name().toLowerCase(Locale.ROOT);
            if (isDisallowedHeader(name)) {
                continue;
            }
            if ("cookie".equals(name)) {
                for (String pair : header.value().split(";")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0) {
                        addValue(cookies, pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
                    }
                }
            } else {
                addValue(headers, name, header.value());
            }
        }
        // An HTTP/2 viewer names the host in :authority, which CloudFront hands the function as host.
        if (!headers.has("host") && viewerHost != null) {
            addValue(headers, "host", viewerHost);
        }
        return event;
    }

    private static void addValue(ObjectNode fields, String name, String value) {
        JsonNode existing = fields.get(name);
        if (existing == null) {
            fields.putObject(name).put("value", value);
            return;
        }
        ObjectNode field = (ObjectNode) existing;
        if (!field.has("multiValue")) {
            field.putArray("multiValue").addObject().put("value", field.path("value").asString());
        }
        ((ArrayNode) field.get("multiValue")).addObject().put("value", value);
    }

    private static void addSetCookie(ObjectNode cookies, String setCookie) {
        int semicolon = setCookie.indexOf(';');
        String pair = semicolon >= 0 ? setCookie.substring(0, semicolon) : setCookie;
        int eq = pair.indexOf('=');
        if (eq <= 0) {
            return;
        }
        String name = pair.substring(0, eq).trim();
        if (name.isEmpty()) {
            return;
        }
        String value = pair.substring(eq + 1).trim();
        String attributes = semicolon >= 0 ? setCookie.substring(semicolon + 1).trim() : null;
        JsonNode existing = cookies.get(name);
        if (existing == null) {
            ObjectNode cookie = cookies.putObject(name);
            cookie.put("value", value);
            if (attributes != null && !attributes.isBlank()) {
                cookie.put("attributes", attributes);
            }
            return;
        }
        ObjectNode field = (ObjectNode) existing;
        if (!field.has("multiValue")) {
            ArrayNode multi = field.putArray("multiValue");
            ObjectNode first = multi.addObject();
            first.put("value", field.path("value").asString());
            if (field.has("attributes")) {
                first.put("attributes", field.path("attributes").asString());
            }
        }
        ObjectNode entry = ((ArrayNode) field.get("multiValue")).addObject();
        entry.put("value", value);
        if (attributes != null && !attributes.isBlank()) {
            entry.put("attributes", attributes);
        }
    }

    static String newRequestId() {
        byte[] bytes = new byte[42];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().encodeToString(bytes);
    }

    private static CloudFrontViewerRequestResult.Generated generatedResponse(JsonNode result) {
        requireOnlyFields(result, RESPONSE_FIELDS, "response");
        Integer status = statusCode(result.get("statusCode"));
        if (status == null) {
            throw new InvalidResultException(
                    "response.statusCode is missing or not an integer between 200 and 599");
        }
        validateOptionalString(result, "statusDescription", "response.statusDescription");
        return new CloudFrontViewerRequestResult.Generated(status, responseHeaders(result, null),
                responseBody(result.get("body")));
    }

    private static Integer statusCode(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            return null;
        }
        int status = JsonNodes.intValue(node);
        return status >= 200 && status <= 599 ? status : null;
    }

    private static byte[] responseBody(JsonNode bodyNode) {
        if (bodyNode == null || bodyNode.isNull()) {
            return new byte[0];
        }
        if (bodyNode.isString()) {
            return bodyNode.asString().getBytes(StandardCharsets.UTF_8);
        }
        if (!bodyNode.isObject()) {
            throw new InvalidResultException("response.body is malformed");
        }
        requireOnlyFields(bodyNode, BODY_FIELDS, "response.body");
        String encoding = "text";
        JsonNode encodingNode = bodyNode.get("encoding");
        if (encodingNode != null && !encodingNode.isNull()) {
            if (!encodingNode.isString()
                    || (!"text".equals(encodingNode.asString()) && !"base64".equals(encodingNode.asString()))) {
                throw new InvalidResultException("response.body.encoding must be text or base64");
            }
            encoding = encodingNode.asString();
        }
        JsonNode dataNode = bodyNode.get("data");
        if (dataNode == null || !dataNode.isString()) {
            throw new InvalidResultException("response.body.data is missing or not a string");
        }
        if ("base64".equals(encoding)) {
            try {
                return Base64.getDecoder().decode(dataNode.asString());
            } catch (IllegalArgumentException e) {
                throw new InvalidResultException("response.body.data is not valid base64");
            }
        }
        return dataNode.asString().getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, List<String>> responseHeaders(JsonNode result, JsonNode sentResponse) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        JsonNode returnedHeaders = result.get("headers");
        JsonNode sentHeaders = sentResponse == null ? null : sentResponse.get("headers");
        if (returnedHeaders == null || returnedHeaders.isNull()) {
            if (sentResponse != null) {
                requireReadOnlyHeadersUnchanged(null, sentHeaders, READ_ONLY_VIEWER_RESPONSE_HEADERS,
                        "response.headers");
            }
        } else {
            if (!returnedHeaders.isObject()) {
                throw new InvalidResultException("response.headers is not an object");
            }
            requireLowercaseNames(returnedHeaders, "response.headers");
            requireNoDisallowedHeaders(returnedHeaders, "response.headers");
            if (sentResponse != null) {
                requireReadOnlyHeadersUnchanged(returnedHeaders, sentHeaders, READ_ONLY_VIEWER_RESPONSE_HEADERS,
                        "response.headers");
            }
            for (Map.Entry<String, JsonNode> header : returnedHeaders.properties()) {
                JsonNode sentField = sentHeaders == null ? null : sentHeaders.get(header.getKey());
                headers.put(header.getKey(),
                        resolvedValues(header.getValue(), sentField, false, "response.headers"));
            }
        }
        JsonNode returnedCookies = result.get("cookies");
        if (returnedCookies != null && !returnedCookies.isNull()) {
            if (!returnedCookies.isObject()) {
                throw new InvalidResultException("response.cookies is not an object");
            }
            JsonNode sentCookies = sentResponse == null ? null : sentResponse.get("cookies");
            for (Map.Entry<String, JsonNode> cookie : returnedCookies.properties()) {
                if (cookie.getKey().isEmpty()) {
                    throw new InvalidResultException("response.cookies has an empty cookie name");
                }
                JsonNode sentField = sentCookies == null ? null : sentCookies.get(cookie.getKey());
                for (FieldValue value : resolveField(cookie.getValue(), sentField, true, "response.cookies")) {
                    String attributes = value.attributes();
                    String setCookie = cookie.getKey() + "=" + value.value()
                            + (attributes == null || attributes.isBlank() ? "" : "; " + attributes);
                    headers.computeIfAbsent("set-cookie", ignored -> new ArrayList<>()).add(setCookie);
                }
            }
        }
        return headers;
    }

    private static CloudFrontViewerRequestResult.Request editedRequest(
            JsonNode result, JsonNode sentRequest, CloudFrontViewerRequestResult.Request original) {
        requireOnlyFields(result, REQUEST_FIELDS, "request");
        JsonNode methodNode = result.get("method");
        if (methodNode == null || !methodNode.isString()
                || !original.viewer().method().equals(methodNode.asString())) {
            throw new InvalidResultException("request.method is missing or was modified");
        }
        JsonNode uriNode = result.get("uri");
        if (uriNode == null || !uriNode.isString()) {
            throw new InvalidResultException("request.uri is missing or not a string");
        }
        String uri = uriNode.asString();
        if (!uri.startsWith("/")) {
            throw new InvalidResultException("request.uri must start with /");
        }
        try {
            CloudFrontServingController.decodedViewerPath(uri);
        } catch (IllegalArgumentException e) {
            throw new InvalidResultException("request.uri is not a valid path");
        }
        String query = editedQuery(result.get("querystring"), sentRequest.get("querystring"),
                original.viewer().rawQuery());
        JsonNode returnedHeaders = result.get("headers");
        if (returnedHeaders == null || !returnedHeaders.isObject()) {
            throw new InvalidResultException("request.headers is missing or not an object");
        }
        JsonNode returnedCookies = result.get("cookies");
        if (returnedCookies == null || !returnedCookies.isObject()) {
            throw new InvalidResultException("request.cookies is missing or not an object");
        }
        requireLowercaseNames(returnedHeaders, "request.headers");
        requireNoDisallowedHeaders(returnedHeaders, "request.headers");
        requireReadOnlyHeadersUnchanged(returnedHeaders, sentRequest.get("headers"),
                READ_ONLY_VIEWER_REQUEST_HEADERS, "request.headers");
        CloudFrontOriginRequestBuilder.ViewerRequest viewer = original.viewer();
        List<CloudFrontOriginRequestBuilder.Header> headers = viewer.headers();
        boolean headersChanged = !returnedHeaders.equals(sentRequest.get("headers"));
        boolean cookiesChanged = !returnedCookies.equals(sentRequest.get("cookies"));
        if (headersChanged || cookiesChanged) {
            List<CloudFrontOriginRequestBuilder.Header> edited = new ArrayList<>();
            JsonNode sentHeaders = sentRequest.get("headers");
            for (Map.Entry<String, JsonNode> header : returnedHeaders.properties()) {
                JsonNode sentField = sentHeaders.get(header.getKey());
                for (String value : resolvedValues(header.getValue(), sentField, false, "request.headers")) {
                    edited.add(new CloudFrontOriginRequestBuilder.Header(header.getKey(), value));
                }
            }
            JsonNode sentCookies = sentRequest.get("cookies");
            List<String> cookiePairs = new ArrayList<>();
            for (Map.Entry<String, JsonNode> cookie : returnedCookies.properties()) {
                if (cookie.getKey().isEmpty()) {
                    throw new InvalidResultException("request.cookies has an empty cookie name");
                }
                JsonNode sentField = sentCookies.get(cookie.getKey());
                for (String value : resolvedValues(cookie.getValue(), sentField, true, "request.cookies")) {
                    cookiePairs.add(cookie.getKey() + "=" + value);
                }
            }
            if (!cookiePairs.isEmpty()) {
                edited.add(new CloudFrontOriginRequestBuilder.Header("cookie", String.join("; ", cookiePairs)));
            }
            headers = edited;
        }
        return new CloudFrontViewerRequestResult.Request(uri,
                new CloudFrontOriginRequestBuilder.ViewerRequest(viewer.method(), headers,
                        query == null || query.isEmpty() ? null : query, viewer.clientAddress(),
                        viewer.clientPort(), viewer.scheme(), viewer.httpVersion()));
    }

    private static String editedQuery(JsonNode returnedQuery, JsonNode sentQuery, String originalRawQuery) {
        if (returnedQuery == null || returnedQuery.isNull()) {
            throw new InvalidResultException("request.querystring is missing");
        }
        if (returnedQuery.isString()) {
            String query = returnedQuery.asString();
            if (!validQueryString(query)) {
                throw new InvalidResultException("request.querystring contains invalid characters");
            }
            return query;
        }
        if (!returnedQuery.isObject()) {
            throw new InvalidResultException("request.querystring is malformed");
        }
        if (sentQuery != null && returnedQuery.equals(sentQuery)) {
            return originalRawQuery;
        }
        return encodeQuery(returnedQuery, sentQuery);
    }

    private static boolean validQueryString(String query) {
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c == ' ' || c == '#' || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    private static String encodeQuery(JsonNode query, JsonNode sentQuery) {
        List<String> pairs = new ArrayList<>();
        for (Map.Entry<String, JsonNode> parameter : query.properties()) {
            if (parameter.getKey().isEmpty()) {
                throw new InvalidResultException("request.querystring has an empty parameter name");
            }
            JsonNode sentField = sentQuery == null ? null : sentQuery.get(parameter.getKey());
            for (String value : resolvedValues(parameter.getValue(), sentField, false, "request.querystring")) {
                pairs.add(encode(parameter.getKey()) + "=" + encode(value));
            }
        }
        return String.join("&", pairs);
    }

    private static List<String> resolvedValues(JsonNode field, JsonNode sentField, boolean cookie, String path) {
        List<String> values = new ArrayList<>();
        for (FieldValue resolved : resolveField(field, sentField, cookie, path)) {
            values.add(resolved.value());
        }
        return values;
    }

    /**
     * Resolves one query string, header or cookie field with the CloudFront Functions rules: a
     * modified {@code multiValue} wins; otherwise a modified {@code value} replaces the first value
     * and the remaining {@code multiValue} entries stay unchanged.
     */
    private static List<FieldValue> resolveField(JsonNode field, JsonNode sentField, boolean cookie, String path) {
        if (field == null || !field.isObject()) {
            throw new InvalidResultException(path + " field is not an object");
        }
        requireOnlyFields(field, cookie ? COOKIE_FIELD_PROPERTIES : FIELD_PROPERTIES, path + " field");
        JsonNode valueNode = field.get("value");
        if (valueNode == null || !valueNode.isString()) {
            throw new InvalidResultException(path + " field has no string value");
        }
        String attributes = cookie ? optionalString(field, "attributes", path + " cookie attributes") : null;
        JsonNode multiNode = field.get("multiValue");
        if (multiNode != null && !multiNode.isNull()) {
            if (!multiNode.isArray()) {
                throw new InvalidResultException(path + " multiValue is not an array");
            }
            List<FieldValue> returnedEntries = parseEntries(multiNode, cookie, path);
            JsonNode sentMultiNode = sentField == null || !sentField.isObject()
                    ? null : sentField.get("multiValue");
            if (sentMultiNode == null || !sentMultiNode.isArray() || !sentMultiNode.equals(multiNode)) {
                return returnedEntries;
            }
            List<FieldValue> sentEntries = parseEntries(sentMultiNode, cookie, path);
            List<FieldValue> resolved = new ArrayList<>(sentEntries.size());
            resolved.add(new FieldValue(valueNode.asString(), attributes));
            for (int i = 1; i < sentEntries.size(); i++) {
                resolved.add(sentEntries.get(i));
            }
            return resolved;
        }
        return List.of(new FieldValue(valueNode.asString(), attributes));
    }

    private static List<FieldValue> parseEntries(JsonNode array, boolean cookie, String path) {
        List<FieldValue> entries = new ArrayList<>();
        for (JsonNode entry : array) {
            if (entry == null || !entry.isObject()) {
                throw new InvalidResultException(path + " multiValue entry is not an object");
            }
            requireOnlyFields(entry, cookie ? COOKIE_ENTRY_PROPERTIES : FIELD_ENTRY_PROPERTIES,
                    path + " multiValue entry");
            JsonNode valueNode = entry.get("value");
            if (valueNode == null || !valueNode.isString()) {
                throw new InvalidResultException(path + " multiValue entry has no string value");
            }
            String attributes = cookie ? optionalString(entry, "attributes", path + " cookie attributes") : null;
            entries.add(new FieldValue(valueNode.asString(), attributes));
        }
        return entries;
    }

    private static void validateOptionalString(JsonNode object, String name, String path) {
        optionalString(object, name, path);
    }

    private static String optionalString(JsonNode object, String name, String path) {
        JsonNode node = object.get(name);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw new InvalidResultException(path + " is not a string");
        }
        return node.asString();
    }

    private static void requireOnlyFields(JsonNode node, Set<String> allowed, String path) {
        for (Map.Entry<String, JsonNode> property : node.properties()) {
            if (!allowed.contains(property.getKey())) {
                throw new InvalidResultException(path + " has an unexpected field: " + property.getKey());
            }
        }
    }

    private static void requireLowercaseNames(JsonNode fields, String path) {
        for (Map.Entry<String, JsonNode> field : fields.properties()) {
            String name = field.getKey();
            if (name.isEmpty() || !name.equals(name.toLowerCase(Locale.ROOT))) {
                throw new InvalidResultException(path + " must have lowercase field names");
            }
        }
    }

    private static boolean isDisallowedHeader(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        return DISALLOWED_HEADERS.contains(key)
                || key.startsWith("x-amz-cf-")
                || key.startsWith("x-edge-");
    }

    private static void requireNoDisallowedHeaders(JsonNode headers, String path) {
        for (Map.Entry<String, JsonNode> header : headers.properties()) {
            if (isDisallowedHeader(header.getKey())) {
                throw new InvalidResultException(path + " has a disallowed header: " + header.getKey());
            }
        }
    }

    private static void requireReadOnlyHeadersUnchanged(JsonNode returnedHeaders, JsonNode sentHeaders,
                                                        Set<String> readOnly, String path) {
        for (String name : readOnly) {
            JsonNode sentField = sentHeaders == null ? null : sentHeaders.get(name);
            JsonNode returnedField = returnedHeaders == null ? null : returnedHeaders.get(name);
            if (sentField == null && returnedField == null) {
                continue;
            }
            if (sentField == null || returnedField == null) {
                throw new InvalidResultException(path + " changed read-only header " + name);
            }
            List<String> sentValues = resolvedValues(sentField, null, false, path);
            List<String> returnedValues = resolvedValues(returnedField, sentField, false, path);
            if (!sentValues.equals(returnedValues)) {
                throw new InvalidResultException(path + " changed read-only header " + name);
            }
        }
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

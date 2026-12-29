package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamActionRegistry;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The shared machinery behind floci's REST tag paths: resolve the owning service from the
 * request ARN, then apply the {@link TagHandler} wire-shape choices for that service.
 *
 * <p>AWS distinguishes these services by hostname, but floci serves every service on a single
 * port, so a tag path alone is ambiguous. Two paths need this dispatch and each has its own
 * thin controller: {@code SharedTagsController} on {@code /tags/{arn}} (API Gateway, EKS,
 * Scheduler, ...) and {@code V1TagsController} on {@code /v1/tags/{arn}} (AppSync, MSK).
 * The two sets of handlers are kept apart by the {@link V1Tags} qualifier, so a service is
 * only reachable on the path AWS actually defines for it.
 */
public class TagDispatcher {

    private final Map<String, TagHandler> handlersByServiceKey;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    public TagDispatcher(Iterable<TagHandler> handlers,
                         RegionResolver regionResolver,
                         ObjectMapper objectMapper) {
        Map<String, TagHandler> map = new HashMap<>();
        for (TagHandler h : handlers) {
            String serviceKey = h.serviceKey();
            TagHandler existing = map.putIfAbsent(serviceKey, h);
            if (existing != null) {
                throw new IllegalStateException(
                        "Duplicate TagHandler registration for service key '" + serviceKey
                                + "': " + existing.getClass().getName()
                                + " and " + h.getClass().getName());
            }
        }
        this.handlersByServiceKey = Map.copyOf(map);
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    public ObjectNode emptyObject() {
        return objectMapper.createObjectNode();
    }

    public Response listTagsForArn(HttpHeaders headers, String arn) {
        TagHandler handler = resolveHandler(arn);
        String region = regionResolver.resolveRegion(headers);
        Map<String, String> tags = handler.listTags(region, arn);
        return Response.ok(buildListResponse(handler, arn, tags)).build();
    }

    public Response tagResourcePost(HttpHeaders headers, String arn, String body, Response successResponse) {
        TagHandler handler = resolveHandler(arn);
        if (handler.tagResourceUsesPut()) {
            throw new AwsException("MethodNotAllowedException",
                    "POST is not supported for " + handler.serviceKey() + " tag resources; use PUT.", 405);
        }
        return doTagResource(headers, handler, arn, body, successResponse);
    }

    public Response tagResourcePut(HttpHeaders headers, String arn, String body, Response successResponse) {
        TagHandler handler = resolveHandler(arn);
        if (!handler.tagResourceUsesPut()) {
            throw new AwsException("MethodNotAllowedException",
                    "PUT is not supported for " + handler.serviceKey() + " tag resources; use POST.", 405);
        }
        return doTagResource(headers, handler, arn, body, successResponse);
    }

    public Response doTagResource(HttpHeaders headers, TagHandler handler, String arn,
                                  String body, Response successResponse) {
        String region = regionResolver.resolveRegion(headers);
        String effectiveBody = (body == null || body.isBlank()) ? "{}" : body;
        try {
            JsonNode node = handler.strictTagValidation()
                    ? objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(effectiveBody)
                    : objectMapper.readTree(effectiveBody);
            handler.checkTagRequest(arn, node);
            Map<String, String> tags = parseTags(handler, node);
            handler.tagResource(region, arn, tags);
            return successResponse;
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            String code = handler.strictTagValidation()
                    ? handler.tagValidationErrorCode()
                    : "BadRequestException";
            throw new AwsException(code, e.getMessage(), 400);
        }
    }

    public Response untagResourceForArn(HttpHeaders headers, UriInfo uriInfo, String arn, Response successResponse) {
        return untagResourceForArn(headers, uriInfo, arn, successResponse, resolveHandler(arn));
    }

    public Response untagResourceForArn(HttpHeaders headers, UriInfo uriInfo, String arn,
                                        Response successResponse, TagHandler handler) {
        String region = regionResolver.resolveRegion(headers);
        List<String> tagKeys = readTagKeys(handler, uriInfo);
        handler.untagResource(region, arn, tagKeys);
        return successResponse;
    }

    private ObjectNode buildListResponse(TagHandler handler, String arn, Map<String, String> tags) {
        ObjectNode root = objectMapper.createObjectNode();
        if (handler.listsResourceArn()) {
            root.put("ResourceArn", arn);
        }
        String key = handler.tagsBodyKey();
        if (handler.tagsBodyIsList()) {
            ArrayNode arr = root.putArray(key);
            tags.forEach((k, v) -> {
                ObjectNode entry = arr.addObject();
                entry.put(handler.tagEntryKeyName(), k);
                entry.put(handler.tagEntryValueName(), v);
            });
        } else {
            ObjectNode tagsNode = root.putObject(key);
            tags.forEach(tagsNode::put);
        }
        return root;
    }

    public static Map<String, String> parseTags(TagHandler handler, JsonNode node) {
        Map<String, String> tags = new HashMap<>();
        String key = handler.tagsBodyKey();
        if (handler.strictTagValidation() && !node.isObject()) {
            throw SmithyValidationErrors.validationException(
                    "Request payload must be a JSON object");
        }
        JsonNode tagNode = node.get(key);
        if (tagNode == null || tagNode.isNull()) {
            if (handler.strictTagValidation()) {
                throw SmithyValidationErrors.validationException(
                        SmithyValidationErrors.notNull(key));
            }
            return tags;
        }
        if (handler.tagsBodyIsList()) {
            if (!tagNode.isArray()) {
                if (handler.strictTagValidation()) {
                    throw SmithyValidationErrors.validationException(
                            "Value at '" + key + "' failed to satisfy constraint: Member must be a list");
                }
                return tags;
            }
            for (JsonNode entry : tagNode) {
                JsonNode k = entry.get(handler.tagEntryKeyName());
                JsonNode v = entry.get(handler.tagEntryValueName());
                if (k == null || k.isNull() || v == null || v.isNull()) {
                    if (handler.strictTagValidation()) {
                        throw SmithyValidationErrors.validationException(
                                "Tag entries at '" + key + "' must have non-null Key and Value");
                    }
                    continue;
                }
                if (handler.strictTagValidation() && (!k.isString() || !v.isString())) {
                    throw SmithyValidationErrors.validationException(
                            "Tag entries at '" + key
                                    + "' must contain string Key and Value members");
                }
                tags.put(JsonNodes.asText(k), JsonNodes.asText(v));
            }
        } else {
            if (!tagNode.isObject()) {
                if (handler.strictTagValidation()) {
                    throw SmithyValidationErrors.validationException(
                            "Value at '" + key + "' failed to satisfy constraint: Member must be a map");
                }
                return tags;
            }
            tagNode.properties().iterator().forEachRemaining(e -> {
                if (handler.strictTagValidation() && !e.getValue().isString()) {
                    throw SmithyValidationErrors.validationException(
                            "Tag values at '" + key + "' must be strings");
                }
                tags.put(e.getKey(), JsonNodes.asText(e.getValue()));
            });
        }
        return tags;
    }

    private List<String> readTagKeys(TagHandler handler, UriInfo uriInfo) {
        String paramName = handler.tagKeysQueryName();
        List<String> values = uriInfo.getQueryParameters().get(paramName);
        if (handler.strictTagValidation() && !handler.allowEmptyTagKeys()
                && (values == null || values.isEmpty())) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull(paramName));
        }
        return (values == null) ? List.of() : List.copyOf(values);
    }

    public String readResourceArn(String body) {
        try {
            JsonNode node = objectMapper.readTree((body == null || body.isBlank()) ? "{}" : body);
            return JsonNodes.asText(node.path("resourceArn"), null);
        } catch (Exception e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    public TagHandler resolveHandler(String arn) {
        String serviceKey;
        try {
            serviceKey = AwsArnUtils.parse(arn).service();
        } catch (IllegalArgumentException e) {
            throw invalidArn(arn);
        }
        TagHandler handler = handlersByServiceKey.get(serviceKey);
        if (handler == null) {
            // Surface an unregistered service as an invalid-ARN error so floci's
            // internal routing isn't leaked to the client.
            throw invalidArn(arn);
        }
        return handler;
    }

    /**
     * The handler of the service the ARN names, for a request of a method and path that service's AWS model gives.
     * AWS serves a service's tagging on its own routes only, telling the services apart by hostname, so a service
     * whose IAM resources the generated table reads from its modeled routes ({@link RequestResources#readsNamespace})
     * is served on those routes alone, as no other is an operation, and so an action, of the service: the bare
     * {@code /tags}, or a path whose ARN's {@code /} is not encoded, is refused as an ARN this path does not serve
     * ({@link IamActionRegistry#modelRoutes(String, UriInfo)}), and a method its model does not give on the path
     * (Backup's {@code DELETE /tags/{arn}}, as Backup untags on {@code POST /untag/{arn}}) as a method the path does
     * not take, {@code 405 MethodNotAllowedException}.
     */
    public TagHandler resolveHandler(String arn, UriInfo uriInfo, String method) {
        TagHandler handler = resolveHandler(arn);
        String service = AwsArnUtils.parse(arn).service();
        if (!RequestResources.readsNamespace(service)) {
            return handler;
        }
        if (!IamActionRegistry.modelRoutes(service, uriInfo)) {
            throw invalidArn(arn);
        }
        if (!IamActionRegistry.modelRoutes(service, method, uriInfo)) {
            throw new AwsException("MethodNotAllowedException",
                    method + " is not supported for " + handler.serviceKey() + " tag resources.", 405);
        }
        return handler;
    }

    private static AwsException invalidArn(String arn) {
        return new AwsException("BadRequestException", "Invalid resource ARN: " + arn, 400);
    }
}

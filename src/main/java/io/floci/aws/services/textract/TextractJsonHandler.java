package io.floci.aws.services.textract;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.textract.model.Adapter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
/**
 * JSON 1.1 handler for Amazon Textract API operations.
 * Dispatches X-Amz-Target: Textract.* actions to {@link TextractService} and {@link AdapterService}.
 *
 * @see <a href="https://docs.aws.amazon.com/textract/latest/dg/API_Operations.html">Textract API Reference</a>
 */
@ApplicationScoped
public class TextractJsonHandler {
    private static final Logger LOG = Logger.getLogger(TextractJsonHandler.class);
    private final TextractService textractService;
    private final AdapterService adapters;
    private final ObjectMapper objectMapper;
    @Inject
    public TextractJsonHandler(TextractService textractService, AdapterService adapters, ObjectMapper objectMapper) {
        this.textractService = textractService;
        this.adapters = adapters;
        this.objectMapper = objectMapper;
    }
    /**
     * Dispatches Textract actions received via the AwsJson11Controller.
     * The request body's Document content is not decoded — stub ignores it beyond
     * extracting Document.S3Object as an optional mock-response lookup key (see
     * {@link TextractService}); a Bytes-based Document has no such key, so mock
     * lookup is simply skipped and the default stub applies, same as always.
     */
    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("Textract action: {0}", action);
        return switch (action) {
            case "DetectDocumentText"         -> textractService.detectDocumentText(
                    extractS3Key(request, "Document"));
            case "AnalyzeDocument"            -> textractService.analyzeDocument(
                    extractS3Key(request, "Document"));
            case "StartDocumentTextDetection" -> textractService.startDocumentTextDetection();
            case "GetDocumentTextDetection"   -> textractService.getDocumentTextDetection(
                    getStringField(request, "JobId"));
            case "StartDocumentAnalysis"      -> textractService.startDocumentAnalysis();
            case "GetDocumentAnalysis"        -> textractService.getDocumentAnalysis(
                    getStringField(request, "JobId"));
            case "CreateAdapter"              -> createAdapter(request, region);
            case "GetAdapter"                 -> getAdapter(request, region);
            case "UpdateAdapter"              -> updateAdapter(request, region);
            case "DeleteAdapter"              -> deleteAdapter(request, region);
            case "ListAdapters"               -> listAdapters(request, region);
            case "TagResource"                -> tagResource(request, region);
            case "UntagResource"              -> untagResource(request, region);
            case "ListTagsForResource"        -> listTagsForResource(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException",
                            "Unknown operation: Textract." + action))
                    .build();
        };
    }
    private Response createAdapter(JsonNode request, String region) {
        TextractRequestShapes.check("CreateAdapter", request);
        Adapter.Creation creation = new Adapter.Creation(getStringField(request, "AdapterName"),
                getStringField(request, "Description"), getStringField(request, "AutoUpdate"),
                JsonNodes.asTexts(request.path("FeatureTypes")), JsonNodes.asTextMap(request.path("Tags")));
        Adapter adapter = adapters.create(creation, getStringField(request, "ClientRequestToken"), region);
        return Response.ok(objectMapper.createObjectNode().put("AdapterId", adapter.id())).build();
    }
    private Response getAdapter(JsonNode request, String region) {
        TextractRequestShapes.check("GetAdapter", request);
        Adapter adapter = adapters.get(getStringField(request, "AdapterId"), region);
        ObjectNode response = details(adapter);
        if (!adapter.tags().isEmpty()) {
            response.set("Tags", tagMap(adapter.tags()));
        }
        return Response.ok(response).build();
    }
    private Response updateAdapter(JsonNode request, String region) {
        TextractRequestShapes.check("UpdateAdapter", request);
        return Response.ok(details(adapters.update(getStringField(request, "AdapterId"),
                getStringField(request, "AdapterName"), getStringField(request, "Description"),
                getStringField(request, "AutoUpdate"), region))).build();
    }
    private Response deleteAdapter(JsonNode request, String region) {
        TextractRequestShapes.check("DeleteAdapter", request);
        adapters.delete(getStringField(request, "AdapterId"), region);
        return empty();
    }
    private Response listAdapters(JsonNode request, String region) {
        TextractRequestShapes.check("ListAdapters", request);
        PaginatedResult<Adapter> page = adapters.list(
                AwsJsonTimestamp.epochSeconds(request, "AfterCreationTime", "SerializationException"),
                AwsJsonTimestamp.epochSeconds(request, "BeforeCreationTime", "SerializationException"),
                request.hasNonNull("MaxResults") ? JsonNodes.intValue(request.get("MaxResults")) : null,
                getStringField(request, "NextToken"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("Adapters").addAll(page.items().stream().map(this::summary).toList());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }
    private Response tagResource(JsonNode request, String region) {
        TextractRequestShapes.check("TagResource", request);
        adapters.tag(getStringField(request, "ResourceARN"), JsonNodes.asTextMap(request.path("Tags")), region);
        return empty();
    }
    private Response untagResource(JsonNode request, String region) {
        TextractRequestShapes.check("UntagResource", request);
        List<String> keys = JsonNodes.asTexts(request.path("TagKeys"));
        adapters.untag(getStringField(request, "ResourceARN"), keys, region);
        return empty();
    }
    private Response listTagsForResource(JsonNode request, String region) {
        TextractRequestShapes.check("ListTagsForResource", request);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Tags", tagMap(adapters.tags(getStringField(request, "ResourceARN"), region)));
        return Response.ok(response).build();
    }
    /** What a listing says of an adapter. */
    private ObjectNode summary(Adapter adapter) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("AdapterId", adapter.id());
        node.put("AdapterName", adapter.name());
        node.put("CreationTime", EpochSeconds.fromInstant(adapter.createdAt()));
        node.set("FeatureTypes", objectMapper.valueToTree(adapter.featureTypes()));
        return node;
    }
    private ObjectNode details(Adapter adapter) {
        ObjectNode node = summary(adapter);
        node.put("AutoUpdate", adapter.autoUpdate());
        if (adapter.description() != null) {
            node.put("Description", adapter.description());
        }
        return node;
    }
    private ObjectNode tagMap(Map<String, String> tags) {
        ObjectNode node = objectMapper.createObjectNode();
        tags.forEach(node::put);
        return node;
    }
    private Response empty() {
        return Response.ok(objectMapper.createObjectNode()).build();
    }
    private String getStringField(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return (value != null && !value.isNull()) ? JsonNodes.asText(value) : null;
    }
    /**
     * Extracts an optional "Bucket/Name" mock-response lookup key from an S3Object-backed
     * document field. Returns null when the field is absent, not an object, or Bytes-backed
     * (no S3Object) — every caller treats a null key as "mock lookup does not apply".
     */
    private String extractS3Key(JsonNode request, String field) {
        if (request == null) {
            return null;
        }
        JsonNode s3Object = request.path(field).path("S3Object");
        if (!s3Object.isObject()) {
            return null;
        }
        JsonNode bucket = s3Object.get("Bucket");
        JsonNode name = s3Object.get("Name");
        if (bucket == null || !bucket.isString() || name == null || !name.isString()) {
            return null;
        }
        return JsonNodes.asText(bucket) + "/" + JsonNodes.asText(name);
    }
}

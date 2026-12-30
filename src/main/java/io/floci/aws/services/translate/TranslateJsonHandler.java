package io.floci.aws.services.translate;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.translate.model.Terminology;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.BinaryNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
/**
 * JSON 1.1 handler for Amazon Translate API operations.
 * Dispatches X-Amz-Target: AWSShineFrontendService_20170701.* actions to {@link TranslateService}.
 *
 * @see <a href="https://docs.aws.amazon.com/translate/latest/APIReference/welcome.html">Translate API Reference</a>
 */
@ApplicationScoped
public class TranslateJsonHandler {
    private static final Logger LOG = Logger.getLogger(TranslateJsonHandler.class);
    private final TranslateService translateService;
    private final TerminologyService terminologies;
    private final ObjectMapper objectMapper;
    @Inject
    public TranslateJsonHandler(TranslateService translateService, TerminologyService terminologies,
                                ObjectMapper objectMapper) {
        this.translateService = translateService;
        this.terminologies = terminologies;
        this.objectMapper = objectMapper;
    }
    /**
     * Dispatches Translate actions received via the AwsJson11Controller. Parallel data and the
     * asynchronous batch jobs are out of scope.
     */
    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("Translate action: {0}", action);
        return switch (action) {
            case "TranslateText" -> translateService.translateText(
                    getStringField(request, "Text"),
                    getTerminologyNames(request),
                    getStringField(request, "SourceLanguageCode"),
                    getStringField(request, "TargetLanguageCode"), region);
            case "TranslateDocument" -> translateService.translateDocument(
                    getNestedBlobField(request, "Document", "Content"),
                    getNestedStringField(request, "Document", "ContentType"),
                    getTerminologyNames(request),
                    getStringField(request, "SourceLanguageCode"),
                    getStringField(request, "TargetLanguageCode"), region);
            case "ListLanguages" -> translateService.listLanguages(
                    getStringField(request, "DisplayLanguageCode"));
            case "ImportTerminology" -> importTerminology(request, region);
            case "GetTerminology" -> getTerminology(request, region);
            case "ListTerminologies" -> listTerminologies(request, region);
            case "DeleteTerminology" -> deleteTerminology(request, region);
            case "TagResource" -> tagResource(request);
            case "UntagResource" -> untagResource(request);
            case "ListTagsForResource" -> listTagsForResource(request);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException",
                            "Unknown operation: AWSShineFrontendService_20170701." + action))
                    .build();
        };
    }
    /**
     * Dispatches Translate actions received over smithy-rpc-v2-cbor. Requests go through
     * {@link #handle}, which already accepts a CBOR byte string for blob members; on the
     * way back, the blob {@code TranslatedDocument.Content} (base64 text in JSON 1.1) is
     * turned into raw bytes so the CBOR serializer emits it as a byte string.
     */
    public Response handleCbor(String action, JsonNode request, String region) {
        Response response = handle(action, request, region);
        if ("TranslateDocument".equals(action) && response.getEntity() instanceof ObjectNode root) {
            JsonNode document = root.get("TranslatedDocument");
            if (document instanceof ObjectNode documentNode && documentNode.path("Content").isString()) {
                byte[] bytes = Base64.getDecoder().decode(documentNode.get("Content").stringValue(null));
                documentNode.set("Content", BinaryNode.valueOf(bytes));
            }
        }
        return response;
    }

    private Response importTerminology(JsonNode request, String region) {
        TranslateRequestShapes.check("ImportTerminology", request);
        Terminology imported = terminologies.importTerminology(new TerminologyService.Import(
                getStringField(request, "Name"), getStringField(request, "Description"),
                getNestedStringField(request, "TerminologyData", "Format"),
                getNestedStringField(request, "TerminologyData", "Directionality"),
                getNestedStringField(request, "EncryptionKey", "Id"),
                getNestedBlobField(request, "TerminologyData", "File"), distinctTags(request)), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TerminologyProperties", properties(imported));
        return Response.ok(response).build();
    }

    private Response getTerminology(JsonNode request, String region) {
        TranslateRequestShapes.check("GetTerminology", request);
        Terminology terminology = terminologies.getTerminology(getStringField(request, "Name"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TerminologyProperties", properties(terminology));
        response.putObject("TerminologyDataLocation").put("RepositoryType", "S3")
                .put("Location", terminologies.location(terminology, getStringField(request, "TerminologyDataFormat")));
        return Response.ok(response).build();
    }

    private Response listTerminologies(JsonNode request, String region) {
        TranslateRequestShapes.check("ListTerminologies", request);
        PaginatedResult<Terminology> page = terminologies.listTerminologies(
                Pagination.parseMaxResults(request, "MaxResults", "ValidationException"),
                getStringField(request, "NextToken"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray("TerminologyPropertiesList");
        page.items().forEach(terminology -> list.add(properties(terminology)));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response deleteTerminology(JsonNode request, String region) {
        TranslateRequestShapes.check("DeleteTerminology", request);
        terminologies.deleteTerminology(getStringField(request, "Name"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response tagResource(JsonNode request) {
        TranslateRequestShapes.check("TagResource", request);
        terminologies.tagResource(getStringField(request, "ResourceArn"), distinctTags(request));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response untagResource(JsonNode request) {
        TranslateRequestShapes.check("UntagResource", request);
        terminologies.untagResource(getStringField(request, "ResourceArn"),
                request.path("TagKeys").valueStream().map(JsonNodes::asText).toList());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response listTagsForResource(JsonNode request) {
        TranslateRequestShapes.check("ListTagsForResource", request);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tags = response.putArray("Tags");
        terminologies.listTags(getStringField(request, "ResourceArn"))
                .forEach((key, value) -> tags.addObject().put("Key", key).put("Value", value));
        return Response.ok(response).build();
    }

    private static Map<String, String> distinctTags(JsonNode request) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : request.path("Tags")) {
            String key = JsonNodes.asText(tag.path("Key"));
            if (key.toLowerCase(Locale.ROOT).startsWith("aws:")) {
                throw new AwsException("InvalidParameterValueException",
                        "A tag key cannot start with aws:, which is reserved for system tags.", 400);
            }
            if (tags.putIfAbsent(key, JsonNodes.asText(tag.path("Value"))) != null) {
                throw new AwsException("InvalidParameterValueException",
                        "Tags has the key " + key + " more than once.", 400);
            }
        }
        return tags;
    }

    private ObjectNode properties(Terminology terminology) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", terminology.name());
        if (terminology.description() != null) {
            node.put("Description", terminology.description());
        }
        node.put("Arn", terminology.arn());
        node.put("SourceLanguageCode", terminology.sourceLanguageCode());
        ArrayNode targets = node.putArray("TargetLanguageCodes");
        terminology.targetLanguageCodes().forEach(targets::add);
        if (terminology.encryptionKeyId() != null) {
            node.putObject("EncryptionKey").put("Type", "KMS").put("Id", terminology.encryptionKeyId());
        }
        node.put("SizeBytes", terminology.sizeBytes());
        node.put("TermCount", terminology.termCount());
        node.put("CreatedAt", EpochSeconds.fromInstant(terminology.createdAt()));
        node.put("LastUpdatedAt", EpochSeconds.fromInstant(terminology.lastUpdatedAt()));
        if (terminology.directionality() != null) {
            node.put("Directionality", terminology.directionality());
        }
        if (terminology.skippedTermCount() > 0) {
            node.put("SkippedTermCount", terminology.skippedTermCount());
        }
        node.put("Format", terminology.format());
        return node;
    }

    private List<String> getTerminologyNames(JsonNode request) {
        JsonNode names = request == null ? null : request.get("TerminologyNames");
        if (names == null || names.isNull()) {
            return List.of();
        }
        if (!names.isArray() || names.valueStream().anyMatch(name -> !name.isString())) {
            throw new AwsException("SerializationException",
                    "Unable to unmarshal request; the value for 'TerminologyNames' is not a list of strings.", 400);
        }
        return names.valueStream().map(JsonNodes::asText).toList();
    }

    /**
     * Extracts a string-typed field. A present-but-wrong-typed value is a shape/marshalling
     * mismatch caught at the protocol layer before operation-specific validation, matching
     * {@link ComprehendJsonHandler}. It must not be silently coerced, nor conflated with a
     * missing field (a modeled business error handled in {@link TranslateService}).
     */
    private String getStringField(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new AwsException("SerializationException",
                    "Unable to unmarshal request; the value for '" + field + "' is not a string.", 400);
        }
        return JsonNodes.asText(value);
    }
    /**
     * Extracts a blob field nested one level under {@code parent} (e.g. Document.Content) as
     * base64 text. JSON 1.1 carries a blob as a base64 string; the CBOR protocols carry it as
     * a byte string, which decodes to a binary node and is re-encoded here, so the service
     * sees the same base64 form either way (as {@code KinesisJsonHandler} does for Data).
     */
    private String getNestedBlobField(JsonNode node, String parent, String field) {
        JsonNode parentNode = node == null ? null : node.get(parent);
        if (parentNode != null && parentNode.isObject()) {
            JsonNode value = parentNode.get(field);
            if (value instanceof BinaryNode binary) {
                return Base64.getEncoder().encodeToString(binary.binaryValue());
            }
        }
        return getNestedStringField(node, parent, field);
    }

    /** {@link #getStringField} for a field nested one level under {@code parent} (e.g. Document.Content). */
    private String getNestedStringField(JsonNode node, String parent, String field) {
        JsonNode parentNode = node == null ? null : node.get(parent);
        if (parentNode == null || parentNode.isNull()) {
            return null;
        }
        if (!parentNode.isObject()) {
            throw new AwsException("SerializationException",
                    "Unable to unmarshal request; the value for '" + parent + "' is not a structure.", 400);
        }
        return getStringField(parentNode, field);
    }
}

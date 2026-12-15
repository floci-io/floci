package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.transcribe.model.TranscriptionJob;
import io.floci.aws.services.transcribe.model.VocabularyInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON 1.1 handler for Amazon Transcribe API operations.
 * Dispatches X-Amz-Target: Transcribe.* actions to {@link TranscribeService}.
 *
 * @see <a href="https://docs.aws.amazon.com/transcribe/latest/APIReference/Welcome.html">Transcribe API</a>
 */
@ApplicationScoped
public class TranscribeJsonHandler {

    private static final Logger LOG = Logger.getLogger(TranscribeJsonHandler.class);

    private final TranscribeService transcribeService;
    private final ObjectMapper objectMapper;

    @Inject
    public TranscribeJsonHandler(TranscribeService transcribeService, ObjectMapper objectMapper) {
        this.transcribeService = transcribeService;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request) {
        LOG.debugv("Transcribe action: {0}", action);
        return switch (action) {
            case "StartTranscriptionJob" -> {
                TranscriptionJob job = transcribeService.startTranscriptionJob(
                        getStringField(request, "TranscriptionJobName"),
                        getMediaFileUri(request),
                        getStringField(request, "LanguageCode"),
                        getStringField(request, "MediaFormat"),
                        getTags(request));
                yield Response.ok(Map.of("TranscriptionJob", job)).build();
            }
            case "GetTranscriptionJob" -> {
                TranscriptionJob job = transcribeService.getTranscriptionJob(
                        getStringField(request, "TranscriptionJobName"));
                yield Response.ok(Map.of("TranscriptionJob", job)).build();
            }
            case "ListTranscriptionJobs" -> {
                TranscribeService.ListTranscriptionJobsResult result = transcribeService.listTranscriptionJobs(
                        getStringField(request, "Status"),
                        getStringField(request, "JobNameContains"),
                        getStringField(request, "NextToken"),
                        getIntField(request, "MaxResults"));
                ObjectNode root = objectMapper.createObjectNode();
                if (result.status() != null) {
                    root.put("Status", result.status());
                }
                root.set("TranscriptionJobSummaries",
                        objectMapper.valueToTree(result.summaries()));
                if (result.nextToken() != null) {
                    root.put("NextToken", result.nextToken());
                }
                yield Response.ok(root).build();
            }
            case "DeleteTranscriptionJob" -> {
                transcribeService.deleteTranscriptionJob(
                        getStringField(request, "TranscriptionJobName"));
                yield Response.ok(objectMapper.createObjectNode()).build();
            }
            case "CreateVocabulary" -> {
                VocabularyInfo vocab = transcribeService.createVocabulary(
                        getStringField(request, "VocabularyName"),
                        getStringField(request, "LanguageCode"),
                        getTags(request));
                yield Response.ok(vocab).build();
            }
            case "GetVocabulary" -> {
                VocabularyInfo vocab = transcribeService.getVocabulary(
                        getStringField(request, "VocabularyName"));
                yield Response.ok(vocab).build();
            }
            case "ListVocabularies" -> {
                TranscribeService.ListVocabulariesResult result = transcribeService.listVocabularies(
                        getStringField(request, "StateEquals"),
                        getStringField(request, "NameContains"),
                        getStringField(request, "NextToken"),
                        getIntField(request, "MaxResults"));
                ObjectNode root = objectMapper.createObjectNode();
                if (result.status() != null) {
                    root.put("Status", result.status());
                }
                root.set("Vocabularies", objectMapper.valueToTree(result.vocabularies()));
                if (result.nextToken() != null) {
                    root.put("NextToken", result.nextToken());
                }
                yield Response.ok(root).build();
            }
            case "DeleteVocabulary" -> {
                transcribeService.deleteVocabulary(
                        getStringField(request, "VocabularyName"));
                yield Response.ok(objectMapper.createObjectNode()).build();
            }
            case "TagResource" -> {
                transcribeService.tagResource(getStringField(request, "ResourceArn"), getTags(request));
                yield Response.ok(objectMapper.createObjectNode()).build();
            }
            case "UntagResource" -> {
                transcribeService.untagResource(getStringField(request, "ResourceArn"), getTagKeys(request));
                yield Response.ok(objectMapper.createObjectNode()).build();
            }
            case "ListTagsForResource" -> {
                String resourceArn = getStringField(request, "ResourceArn");
                Map<String, String> tags = transcribeService.listTagsForResource(resourceArn);
                ObjectNode root = objectMapper.createObjectNode();
                root.put("ResourceArn", resourceArn);
                ArrayNode tagList = root.putArray("Tags");
                tags.forEach((key, value) -> tagList.addObject().put("Key", key).put("Value", value));
                yield Response.ok(root).build();
            }
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException",
                            "Unknown operation: Transcribe." + action))
                    .build();
        };
    }

    private String getStringField(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return (value != null && !value.isNull()) ? JsonNodes.asText(value) : null;
    }

    private Map<String, String> getTags(JsonNode request) {
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagList = request == null ? null : request.get("Tags");
        if (tagList == null || tagList.isNull()) {
            return tags;
        }
        if (!tagList.isArray()) {
            throw new AwsException("BadRequestException", "Tags must be a list of Key and Value pairs.", 400);
        }
        for (int index = 0; index < tagList.size(); index++) {
            JsonNode tag = tagList.get(index);
            String path = "Tags." + (index + 1) + ".member.";
            if (!tag.path("Key").isString() || JsonNodes.asText(tag.path("Key")).isEmpty()) {
                throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull(path + "Key"));
            }
            if (!tag.path("Value").isString()) {
                throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull(path + "Value"));
            }
            tags.put(JsonNodes.asText(tag.get("Key")), JsonNodes.asText(tag.get("Value")));
        }
        return tags;
    }

    private List<String> getTagKeys(JsonNode request) {
        List<String> tagKeys = new ArrayList<>();
        JsonNode keyList = request == null ? null : request.get("TagKeys");
        if (keyList == null || keyList.isNull()) {
            return tagKeys;
        }
        if (!keyList.isArray()) {
            throw new AwsException("BadRequestException", "TagKeys must be a list of tag keys.", 400);
        }
        for (int index = 0; index < keyList.size(); index++) {
            JsonNode key = keyList.get(index);
            if (!key.isString() || JsonNodes.asText(key).isEmpty()) {
                throw SmithyValidationErrors.badRequest(
                        SmithyValidationErrors.notNull("TagKeys." + (index + 1) + ".member"));
            }
            tagKeys.add(JsonNodes.asText(key));
        }
        return tagKeys;
    }

    private String getMediaFileUri(JsonNode request) {
        if (request == null) return null;
        JsonNode media = request.path("Media");
        if (media.isMissingNode()) return null;
        JsonNode uri = media.get("MediaFileUri");
        return (uri != null && !uri.isNull()) ? JsonNodes.asText(uri) : null;
    }

    private Integer getIntField(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return (value != null && !value.isNull()) ? JsonNodes.asInt(value, 0) : null;
    }
}

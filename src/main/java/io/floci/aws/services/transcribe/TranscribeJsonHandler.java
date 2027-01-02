package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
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
 * Dispatches X-Amz-Target: Transcribe.* actions to {@link TranscribeService} and {@link VocabularyService}.
 *
 * @see <a href="https://docs.aws.amazon.com/transcribe/latest/APIReference/Welcome.html">Transcribe API</a>
 */
@ApplicationScoped
public class TranscribeJsonHandler {

    private static final Logger LOG = Logger.getLogger(TranscribeJsonHandler.class);

    private final TranscribeService transcribeService;
    private final VocabularyService vocabularyService;
    private final ObjectMapper objectMapper;

    @Inject
    public TranscribeJsonHandler(TranscribeService transcribeService, VocabularyService vocabularyService,
                                 ObjectMapper objectMapper) {
        this.transcribeService = transcribeService;
        this.vocabularyService = vocabularyService;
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
            case "CreateVocabulary" -> created(VocabularyKind.VOCABULARY, action, request);
            case "GetVocabulary" -> found(VocabularyKind.VOCABULARY, action, request);
            case "ListVocabularies" -> listed(VocabularyKind.VOCABULARY, action, request);
            case "UpdateVocabulary" -> updated(VocabularyKind.VOCABULARY, action, request);
            case "DeleteVocabulary" -> deleted(VocabularyKind.VOCABULARY, action, request);
            case "CreateMedicalVocabulary" -> created(VocabularyKind.MEDICAL, action, request);
            case "GetMedicalVocabulary" -> found(VocabularyKind.MEDICAL, action, request);
            case "ListMedicalVocabularies" -> listed(VocabularyKind.MEDICAL, action, request);
            case "UpdateMedicalVocabulary" -> updated(VocabularyKind.MEDICAL, action, request);
            case "DeleteMedicalVocabulary" -> deleted(VocabularyKind.MEDICAL, action, request);
            case "CreateVocabularyFilter" -> created(VocabularyKind.FILTER, action, request);
            case "GetVocabularyFilter" -> found(VocabularyKind.FILTER, action, request);
            case "ListVocabularyFilters" -> listed(VocabularyKind.FILTER, action, request);
            case "UpdateVocabularyFilter" -> updated(VocabularyKind.FILTER, action, request);
            case "DeleteVocabularyFilter" -> deleted(VocabularyKind.FILTER, action, request);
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

    private Response created(VocabularyKind kind, String action, JsonNode request) {
        TranscribeRequestShapes.check(action, request);
        String languageCode = getStringField(request, "LanguageCode");
        requireMedicalLanguage(kind, languageCode);
        VocabularyInfo created = vocabularyService.create(kind, vocabularyName(kind, request), languageCode,
                terms(kind, request), getTags(request));
        return pending(kind, created, false);
    }

    private Response updated(VocabularyKind kind, String action, JsonNode request) {
        TranscribeRequestShapes.check(action, request);
        String languageCode = getStringField(request, "LanguageCode");
        requireMedicalLanguage(kind, languageCode);
        VocabularyInfo updated = vocabularyService.update(kind, vocabularyName(kind, request), languageCode,
                terms(kind, request));
        return pending(kind, updated, true);
    }

    private Response found(VocabularyKind kind, String action, JsonNode request) {
        TranscribeRequestShapes.check(action, request);
        VocabularyInfo vocabulary = vocabularyService.get(kind, vocabularyName(kind, request));
        ObjectNode root = summary(kind, vocabulary);
        if (vocabulary.failureReason() != null) {
            root.put("FailureReason", vocabulary.failureReason());
        }
        vocabularyService.downloadUri(kind, vocabulary.vocabularyName())
                .ifPresent(uri -> root.put("DownloadUri", uri));
        if (vocabulary.dataAccessRoleArn() != null) {
            root.put("DataAccessRoleArn", vocabulary.dataAccessRoleArn());
        }
        if (vocabulary.encryption() != null) {
            root.set("EncryptionConfiguration", objectMapper.valueToTree(vocabulary.encryption()));
        }
        return Response.ok(root).build();
    }

    private Response listed(VocabularyKind kind, String action, JsonNode request) {
        TranscribeRequestShapes.check(action, request);
        String state = getStringField(request, "StateEquals");
        PaginatedResult<VocabularyInfo> page = vocabularyService.list(kind, state,
                getStringField(request, "NameContains"), getIntField(request, "MaxResults"),
                getStringField(request, "NextToken"));
        ObjectNode root = objectMapper.createObjectNode();
        if (state != null) {
            root.put("Status", state);
        }
        ArrayNode vocabularies = root.putArray(kind == VocabularyKind.FILTER ? "VocabularyFilters" : "Vocabularies");
        page.items().forEach(vocabulary -> vocabularies.add(summary(kind, vocabulary)));
        if (page.nextToken() != null) {
            root.put("NextToken", page.nextToken());
        }
        return Response.ok(root).build();
    }

    private Response deleted(VocabularyKind kind, String action, JsonNode request) {
        TranscribeRequestShapes.check(action, request);
        vocabularyService.delete(kind, vocabularyName(kind, request));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** AWS answers a creation without a time, and has yet to process the terms when it answers either request. */
    private Response pending(VocabularyKind kind, VocabularyInfo vocabulary, boolean withTime) {
        ObjectNode root = summary(kind, vocabulary);
        if (kind != VocabularyKind.FILTER) {
            root.put("VocabularyState", "PENDING");
        }
        if (!withTime) {
            root.remove("LastModifiedTime");
        }
        return Response.ok(root).build();
    }

    private ObjectNode summary(VocabularyKind kind, VocabularyInfo vocabulary) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put(nameMember(kind), vocabulary.vocabularyName());
        root.put("LanguageCode", vocabulary.languageCode());
        root.put("LastModifiedTime", vocabulary.lastModifiedTime());
        if (kind != VocabularyKind.FILTER) {
            root.put("VocabularyState", vocabulary.vocabularyState());
        }
        return root;
    }

    private static String nameMember(VocabularyKind kind) {
        return kind == VocabularyKind.FILTER ? "VocabularyFilterName" : "VocabularyName";
    }

    private String vocabularyName(VocabularyKind kind, JsonNode request) {
        return getStringField(request, nameMember(kind));
    }

    /** "US English (en-US) is the only language supported with Amazon Transcribe Medical" (API Reference). */
    private static void requireMedicalLanguage(VocabularyKind kind, String languageCode) {
        if (kind == VocabularyKind.MEDICAL && !"en-US".equals(languageCode)) {
            throw new AwsException("BadRequestException",
                    "A medical vocabulary can only be in en-US, not in " + languageCode + ".", 400);
        }
    }

    private VocabularyService.Terms terms(VocabularyKind kind, JsonNode request) {
        JsonNode terms = kind.termsMember() == null ? null : request.get(kind.termsMember());
        JsonNode encryption = kind == VocabularyKind.MEDICAL ? null : request.get("EncryptionConfiguration");
        return new VocabularyService.Terms(
                terms == null || terms.isNull() ? null : JsonNodes.asTexts(terms),
                getStringField(request, kind.fileMember()),
                kind == VocabularyKind.MEDICAL ? null : getStringField(request, "DataAccessRoleArn"),
                encryption == null || encryption.isNull() ? null
                        : objectMapper.treeToValue(encryption, VocabularyInfo.Encryption.class));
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

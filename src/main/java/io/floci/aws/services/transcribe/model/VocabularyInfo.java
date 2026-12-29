package io.floci.aws.services.transcribe.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A stored custom vocabulary, medical vocabulary or vocabulary filter. {@code content} is the text of its file, null
 * for a vocabulary stored before Floci kept it, and only one whose file was refused has a {@code failureReason}.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VocabularyInfo(
        @JsonProperty("VocabularyName") String vocabularyName,
        @JsonProperty("LanguageCode") String languageCode,
        @JsonProperty("VocabularyState") String vocabularyState,
        @JsonProperty("LastModifiedTime") Double lastModifiedTime,
        @JsonProperty("Tags") Map<String, String> tags,
        @JsonProperty("Content") String content,
        @JsonProperty("FailureReason") String failureReason,
        @JsonProperty("DataAccessRoleArn") String dataAccessRoleArn,
        @JsonProperty("EncryptionConfiguration") Encryption encryption
) {

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Encryption(@JsonProperty("KMSKey") String kmsKey,
                             @JsonProperty("KMSEncryptionContext") Map<String, String> kmsEncryptionContext) {
    }

    public VocabularyInfo withTags(Map<String, String> newTags) {
        return new VocabularyInfo(vocabularyName, languageCode, vocabularyState, lastModifiedTime, newTags, content,
                failureReason, dataAccessRoleArn, encryption);
    }

    /** This one with the tags of the {@code held} one it replaces, and its language unless this has one. */
    public VocabularyInfo replacing(VocabularyInfo held) {
        return new VocabularyInfo(vocabularyName, languageCode == null ? held.languageCode() : languageCode,
                vocabularyState, lastModifiedTime, held.tags(), content, failureReason, dataAccessRoleArn, encryption);
    }
}

package io.floci.aws.services.transcribe.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VocabularyInfo(
        @JsonProperty("VocabularyName") String vocabularyName,
        @JsonProperty("LanguageCode") String languageCode,
        @JsonProperty("VocabularyState") String vocabularyState,
        @JsonProperty("LastModifiedTime") Long lastModifiedTime,
        @JsonProperty("Tags") Map<String, String> tags
) {
    public VocabularyInfo withTags(Map<String, String> newTags) {
        return new VocabularyInfo(vocabularyName, languageCode, vocabularyState, lastModifiedTime, newTags);
    }
}

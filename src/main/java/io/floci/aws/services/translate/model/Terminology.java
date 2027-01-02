package io.floci.aws.services.translate.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A custom terminology as its last import left it. {@code file} is that import's file in Base64, and
 * {@code directionality} is null when the import named none, which works as {@code UNI}.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Terminology(
        String name,
        String arn,
        String region,
        String description,
        String format,
        String directionality,
        String encryptionKeyId,
        String file,
        int sizeBytes,
        String sourceLanguageCode,
        List<String> targetLanguageCodes,
        int termCount,
        int skippedTermCount,
        Instant createdAt,
        Instant lastUpdatedAt,
        Map<String, String> tags
) {
    public Terminology withTags(Map<String, String> next) {
        return new Terminology(name, arn, region, description, format, directionality, encryptionKeyId, file, sizeBytes,
                sourceLanguageCode, targetLanguageCodes, termCount, skippedTermCount, createdAt, lastUpdatedAt, next);
    }
}

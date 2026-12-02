package io.floci.aws.core.common;

import io.quarkus.jackson.JsonFactoryBuilderCustomizer;
import jakarta.inject.Singleton;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactoryBuilder;

/**
 * Raises this application's Jackson string-length limit so that large inline payloads
 * (e.g. base64-encoded Lambda ZipFile up to ~67 MB) are accepted.
 * AWS allows 50 MB direct upload; base64 expands that by ~33%.
 */
@Singleton
public class JacksonConfig implements JsonFactoryBuilderCustomizer {

    private static final int MAX_STRING_LENGTH = 100_000_000; // 100 MB

    @Override
    public void customize(JsonFactoryBuilder builder) {
        builder.streamReadConstraints(StreamReadConstraints.builder()
                .maxStringLength(MAX_STRING_LENGTH)
                .build());
    }
}

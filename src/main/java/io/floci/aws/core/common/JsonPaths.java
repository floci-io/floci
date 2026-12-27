package io.floci.aws.core.common;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.spi.json.Jackson3JsonNodeJsonProvider;
import com.jayway.jsonpath.spi.mapper.Jackson3MappingProvider;
import tools.jackson.databind.ObjectMapper;

/** The json-path library's configuration, shared by the classes that use it. */
public final class JsonPaths {

    private JsonPaths() {
    }

    /** A json-path configuration over Jackson trees that uses {@code objectMapper}. */
    public static Configuration configuration(ObjectMapper objectMapper) {
        return Configuration.builder()
                .jsonProvider(new Jackson3JsonNodeJsonProvider(objectMapper))
                .mappingProvider(new Jackson3MappingProvider(objectMapper))
                .build();
    }
}

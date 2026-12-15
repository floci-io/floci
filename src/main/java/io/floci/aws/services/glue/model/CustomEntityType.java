package io.floci.aws.services.glue.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public record CustomEntityType(String name, String regexString, List<String> contextWords) {
    public CustomEntityType {
        contextWords = contextWords == null ? null : List.copyOf(contextWords);
    }

    public Map<String, Object> response() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Name", name);
        response.put("RegexString", regexString);
        if (contextWords != null) {
            response.put("ContextWords", contextWords);
        }
        return response;
    }
}

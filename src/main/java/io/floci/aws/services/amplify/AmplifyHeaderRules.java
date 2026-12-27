package io.floci.aws.services.amplify;

import io.floci.aws.core.common.HttpHeaderFields;
import io.floci.aws.core.common.StarWildcard;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The custom headers of a site. A pattern is read as AWS's own emulator reads it: {@code **} stands for any number of
 * path segments, and {@code *} for any characters of one segment.
 */
final class AmplifyHeaderRules {

    /** Headers that describe the connection or the length of the body, which a rule cannot change. */
    private static final Set<String> NOT_SET = Set.of("connection", "content-length", "transfer-encoding", "upgrade");
    private static final String CACHE_CONTROL = "cache-control";
    private static final String ANY_SEGMENTS = "**";

    private AmplifyHeaderRules() {
    }

    /** The headers the {@code rules}, a JSON list, give a response with {@code status} at {@code path}. */
    static Map<String, String> of(String rules, ObjectMapper mapper, String path, int status) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (JsonNode rule : read(rules, mapper)) {
            if (!matches(rule.path("pattern").stringValue(""), path)) {
                continue;
            }
            for (JsonNode header : rule.path("headers")) {
                String key = header.path("key").asString("");
                String name = key.toLowerCase(Locale.ROOT);
                String value = header.path("value").asString("");
                // Cache-Control is only for a 200, so an error is never cached (User Guide, "Custom headers").
                if (HttpHeaderFields.isValid(key, value) && !NOT_SET.contains(name)
                        && (status == 200 || !CACHE_CONTROL.equals(name))) {
                    headers.put(key, value);
                }
            }
        }
        return headers;
    }

    private static JsonNode read(String rules, ObjectMapper mapper) {
        if (rules == null || rules.isEmpty()) {
            return mapper.createArrayNode();
        }
        try {
            return mapper.readTree(rules);
        } catch (JacksonException e) {
            // Amplify keeps a document it cannot read as it was sent, and it has no rules.
            return mapper.createArrayNode();
        }
    }

    static boolean matches(String pattern, String path) {
        return segmentsMatch(List.of(fromRoot(pattern).split("/", -1)), List.of(fromRoot(path).split("/", -1)));
    }

    /** Goes back only to the last {@code **}, so the work is bounded by the product of the two lengths. */
    private static boolean segmentsMatch(List<String> pattern, List<String> path) {
        int inPattern = 0;
        int inPath = 0;
        int resume = -1;
        int swallowed = 0;
        while (inPath < path.size()) {
            if (inPattern < pattern.size() && ANY_SEGMENTS.equals(pattern.get(inPattern))) {
                resume = ++inPattern;
                swallowed = inPath;
            } else if (inPattern < pattern.size() && StarWildcard.matches(pattern.get(inPattern), path.get(inPath))) {
                inPattern++;
                inPath++;
            } else if (resume >= 0) {
                inPattern = resume;
                inPath = ++swallowed;
            } else {
                return false;
            }
        }
        while (inPattern < pattern.size() && ANY_SEGMENTS.equals(pattern.get(inPattern))) {
            inPattern++;
        }
        return inPattern == pattern.size();
    }

    private static String fromRoot(String path) {
        return path.startsWith("/") ? path.substring(1) : path;
    }
}

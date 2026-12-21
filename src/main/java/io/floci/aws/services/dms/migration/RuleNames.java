package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

/**
 * What selection and transformation rules share about names: how a message names a rule, and how an
 * {@code object-locator} name matches a source object's name.
 */
final class RuleNames {

    private RuleNames() {
    }

    /** The rule's {@code rule-name} in quotes, else its {@code rule-id}, for the start of a message. */
    static String label(JsonNode rule) {
        String name = JsonNodes.asText(rule.path("rule-name"), null);
        if (name != null && !name.isBlank()) {
            return "\"" + name + "\"";
        }
        String id = JsonNodes.asText(rule.path("rule-id"), null);
        return id == null ? "without a rule-name" : "\"" + id + "\"";
    }

    /**
     * Whether {@code name} matches {@code pattern}, where {@code %} matches any run of characters and, when
     * {@code underscoreMatchesOne}, {@code _} any one character; otherwise {@code _} is the character itself. The
     * guide gives {@code _} as a wildcard for selection rules only. The match backtracks only to the latest
     * {@code %}, so it takes at most {@code pattern.length() * name.length()} steps whatever the pattern.
     */
    static boolean wildcardMatches(String pattern, String name, boolean underscoreMatchesOne) {
        int p = 0;
        int n = 0;
        int star = -1;
        int resume = 0;
        while (n < name.length()) {
            if (p < pattern.length() && pattern.charAt(p) != '%' && (pattern.charAt(p) == name.charAt(n)
                    || underscoreMatchesOne && pattern.charAt(p) == '_')) {
                p++;
                n++;
            } else if (p < pattern.length() && pattern.charAt(p) == '%') {
                star = p++;
                resume = n;
            } else if (star >= 0) {
                p = star + 1;
                n = ++resume;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '%') {
            p++;
        }
        return p == pattern.length();
    }
}

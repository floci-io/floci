package io.floci.aws.services.datasync;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The patterns of a task's include or exclude filter, matched against a path relative to the source location, as
 * "Transferring specific files, objects, and folders by using filters" of the DataSync user guide defines them:
 * delimited by {@code |}, case sensitive, {@code *} for any characters, a backslash escaping {@code *}, {@code |} and
 * itself, and a pattern that names a folder matching its content.
 */
final class DataSyncFilter {

    private static final String SPECIAL_CHARACTERS = "*|\\";

    private final List<Pattern> patterns;

    private DataSyncFilter(List<Pattern> patterns) {
        this.patterns = patterns;
    }

    /** The filter of a {@code FilterList}, which matches nothing when the list holds no pattern. */
    static DataSyncFilter of(JsonNode filterList) {
        List<Pattern> patterns = new ArrayList<>();
        if (filterList != null) {
            for (JsonNode rule : filterList) {
                addPatterns(JsonNodes.asText(rule.path("Value"), ""), patterns);
            }
        }
        return new DataSyncFilter(patterns);
    }

    boolean isEmpty() {
        return patterns.isEmpty();
    }

    /** Whether any pattern matches {@code path}, which starts with a slash. */
    boolean matches(String path) {
        return patterns.stream().anyMatch(pattern -> pattern.matcher(path).matches());
    }

    private static void addPatterns(String value, List<Pattern> patterns) {
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == '\\') {
                if (i + 1 < value.length() && SPECIAL_CHARACTERS.indexOf(value.charAt(i + 1)) >= 0) {
                    literal.append(value.charAt(++i));
                }
            } else if (character == '|') {
                addPattern(regex, literal, patterns);
            } else if (character == '*') {
                flush(literal, regex);
                regex.append(".*");
            } else {
                literal.append(character);
            }
        }
        addPattern(regex, literal, patterns);
    }

    private static void addPattern(StringBuilder regex, StringBuilder literal, List<Pattern> patterns) {
        while (!literal.isEmpty() && literal.charAt(literal.length() - 1) == '/') {
            literal.setLength(literal.length() - 1);
        }
        flush(literal, regex);
        if (!regex.isEmpty()) {
            patterns.add(Pattern.compile(regex + "(?:/.*)?", Pattern.DOTALL));
            regex.setLength(0);
        }
    }

    private static void flush(StringBuilder literal, StringBuilder regex) {
        if (!literal.isEmpty()) {
            regex.append(Pattern.quote(literal.toString()));
            literal.setLength(0);
        }
    }
}

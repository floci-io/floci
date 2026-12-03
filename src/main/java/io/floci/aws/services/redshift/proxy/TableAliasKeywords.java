package io.floci.aws.services.redshift.proxy;

import java.util.Locale;
import java.util.Set;

/** The words that may follow a table in a {@code FROM} list and so are never its alias. */
final class TableAliasKeywords {

    private static final Set<String> KEYWORDS = Set.of(
            "WHERE", "GROUP", "ORDER", "HAVING", "WINDOW", "QUALIFY", "LIMIT", "OFFSET", "FETCH", "FOR",
            "UNION", "INTERSECT", "EXCEPT", "MINUS", "RETURNING", "SET", "TABLESAMPLE",
            "JOIN", "INNER", "LEFT", "RIGHT", "OUTER", "FULL", "CROSS", "NATURAL", "ON", "USING");

    private TableAliasKeywords() {
    }

    /** Whether an unquoted word after a table is a keyword rather than the table's alias. */
    static boolean isKeyword(String word) {
        return KEYWORDS.contains(word.toUpperCase(Locale.ROOT));
    }
}

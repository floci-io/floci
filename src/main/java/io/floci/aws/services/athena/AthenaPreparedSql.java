package io.floci.aws.services.athena;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The SQL that manages and runs prepared statements
 * (https://docs.aws.amazon.com/athena/latest/ug/querying-with-prepared-statements-querying.html). Athena runs it
 * itself; the engine sees only the statement an {@code EXECUTE} names.
 */
final class AthenaPreparedSql {

    sealed interface Statement {
    }

    /** {@code PREPARE name FROM statement}. */
    record Prepare(String name, String statement) implements Statement {
    }

    /** {@code EXECUTE name [USING value, ...]}; no values without a {@code USING}. */
    record Execute(String name, List<String> values) implements Statement {
    }

    /** {@code DEALLOCATE PREPARE name}. */
    record Deallocate(String name) implements Statement {
    }

    /** Any other statement, which runs as written. */
    record Other() implements Statement {
    }

    /** A name the API accepts: a letter or underscore, then 1 to 255 more characters. */
    private static final String NAME = "([a-zA-Z_][a-zA-Z0-9_@:]{1,255})";
    private static final Pattern PREPARE = Pattern.compile("^PREPARE\\s+" + NAME + "\\s+FROM\\s+(.+)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern EXECUTE = Pattern.compile("^EXECUTE\\s+" + NAME + "(?:\\s+USING\\b\\s*(.+))?$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern DEALLOCATE = Pattern.compile("^DEALLOCATE\\s+PREPARE\\s+" + NAME + "$", Pattern.CASE_INSENSITIVE);

    private AthenaPreparedSql() {
    }

    static Statement parse(String query) {
        Matcher prepare = PREPARE.matcher(AthenaService.statementText(query));
        if (prepare.matches()) {
            return new Prepare(prepare.group(1), prepare.group(2).strip());
        }
        String text = TrinoSqlCompatibility.withoutComments(query).strip();
        Matcher execute = EXECUTE.matcher(text);
        if (execute.matches()) {
            String values = execute.group(2);
            return new Execute(execute.group(1),
                    values == null ? List.of() : TrinoSqlCompatibility.splitTopLevel(values, true));
        }
        Matcher deallocate = DEALLOCATE.matcher(text);
        return deallocate.matches() ? new Deallocate(deallocate.group(1)) : new Other();
    }
}

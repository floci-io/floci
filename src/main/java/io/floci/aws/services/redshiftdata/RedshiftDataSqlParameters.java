package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SqlParameterParser;
import io.floci.aws.core.common.SqlParameterParser.ParsedSql;
import org.postgresql.core.BaseConnection;
import tools.jackson.databind.JsonNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Translates Redshift Data API {@code SqlParameter} bindings into JDBC
 * {@link PreparedStatement} bindings.
 *
 * <p>The Data API uses named placeholders ({@code :name}); JDBC uses positional
 * {@code ?}. {@link #parse(String)} rewrites the SQL to positional form while
 * recording the placeholder order. Redshift Data API parameter values are always
 * strings on the wire, so {@link #bind} binds every placeholder with
 * {@link PreparedStatement#setString}; PostgreSQL coerces to the column type.
 */
final class RedshiftDataSqlParameters {

    private static final Pattern PARAMETER_NAME = Pattern.compile("[0-9a-zA-Z_]+");

    private RedshiftDataSqlParameters() {
    }

    /**
     * Rewrites {@code :name} placeholders to positional {@code ?}, skipping over
     * string literals, quoted identifiers, line and block comments, PostgreSQL
     * {@code ::} casts, dollar-quoted strings, and {@code struct<name:type>} column
     * types so a colon inside any of those is left untouched. Backslash is not treated as a string-literal escape
     * (the PostgreSQL default with {@code standard_conforming_strings} on).
     * A literal {@code ?} is not a Data API placeholder, so each one is written
     * as pgjdbc's {@code ??} escape and reaches the engine as the caller wrote it.
     * pgjdbc undoes the escape in a {@code PreparedStatement} and, in its default
     * query mode, in a plain {@code Statement} too, which is how the Spectrum
     * preparation runs a statement that binds nothing.
     */
    static ParsedSql parse(String sql) {
        return parse(sql, true);
    }

    /**
     * {@link #parse(String)} for the session a statement runs in. One that turned
     * {@code standard_conforming_strings} off reads a backslash in an ordinary string
     * literal as an escape, and pgjdbc scans the statement the same way, so the literal
     * ends where both of them say and a {@code ?} inside it is left as written.
     */
    static ParsedSql parse(String sql, boolean standardConformingStrings) {
        return SqlParameterParser.parse(sql, standardConformingStrings
                ? SqlParameterParser.Options.REDSHIFT
                : SqlParameterParser.Options.REDSHIFT_NON_CONFORMING_STRINGS);
    }

    /**
     * Whether the session behind {@code connection} reports {@code standard_conforming_strings}
     * on, which is what pgjdbc scans a statement with. A connection that is not pgjdbc's has
     * no such setting to report and counts as on, the PostgreSQL default.
     */
    static boolean standardConformingStrings(Connection connection) throws SQLException {
        return !connection.isWrapperFor(BaseConnection.class)
                || connection.unwrap(BaseConnection.class).getStandardConformingStrings();
    }

    /**
     * Binds each positional placeholder from {@code order} with the matching
     * value in {@code valuesByName}.
     *
     * @throws AwsException if a placeholder has no supplied value
     */
    static void bind(PreparedStatement statement, List<String> order, Map<String, String> valuesByName)
            throws SQLException {
        for (int position = 0; position < order.size(); position++) {
            String name = order.get(position);
            if (!valuesByName.containsKey(name)) {
                throw missing(List.of(name));
            }
            statement.setString(position + 1, valuesByName.get(name));
        }
    }

    /**
     * Reads the {@code Parameters} of a request into an insertion-ordered map, requiring them to be exactly the
     * names {@code sqls} reference. AWS refuses a mismatch before it accepts the statement.
     */
    static Map<String, String> parseParameters(JsonNode request, List<String> sqls) {
        Map<String, String> parameters = readParameters(request.get("Parameters"));
        Set<String> referenced = new LinkedHashSet<>();
        for (String sql : sqls) {
            referenced.addAll(parse(sql).parameterOrder());
        }
        List<String> missing = referenced.stream().filter(name -> !parameters.containsKey(name)).toList();
        if (!missing.isEmpty()) {
            throw missing(missing);
        }
        List<String> unused = parameters.keySet().stream().filter(name -> !referenced.contains(name)).toList();
        if (!unused.isEmpty()) {
            throw invalid("Parameters list contains unused parameters. Unused parameters: " + unused);
        }
        return parameters;
    }

    private static Map<String, String> readParameters(JsonNode supplied) {
        if (supplied == null || supplied.isNull()) {
            return Map.of();
        }
        if (!supplied.isArray() || supplied.isEmpty()) {
            throw invalid("Parameters must be a non-empty array of {name, value} objects.");
        }
        Map<String, String> byName = new LinkedHashMap<>();
        for (JsonNode parameter : supplied) {
            JsonNode name = parameter.path("name");
            JsonNode value = parameter.path("value");
            if (!name.isString() || !PARAMETER_NAME.matcher(name.stringValue(null)).matches()
                    || !value.isString() || value.stringValue(null).isEmpty()) {
                throw invalid("Each parameter must have a name matching [0-9a-zA-Z_]+ and a non-empty string value.");
            }
            if (byName.putIfAbsent(name.stringValue(null), value.stringValue(null)) != null) {
                throw invalid("Found duplicate named parameter \"" + name.stringValue(null) + "\"");
            }
        }
        return byName;
    }

    private static AwsException missing(List<String> names) {
        return invalid("Parameters list doesn't contain all parameters. Missing parameters: " + names);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    /**
     * Whether {@code sql} holds more than one statement, applying the same
     * literal / identifier / comment / dollar-quote skipping as {@link #parse}
     * so a {@code ;} inside any of those is not counted. Trailing {@code ;}
     * characters (with only whitespace after) are permitted.
     */
    static boolean isMultiStatement(String sql) {
        return SqlParameterParser.isMultiStatement(sql, SqlParameterParser.Options.REDSHIFT);
    }
}

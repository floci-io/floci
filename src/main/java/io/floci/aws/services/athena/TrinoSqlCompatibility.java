package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Bridges Trino SQL, the dialect Athena engine version 3 runs, and the DuckDB sidecar Floci runs
 * it on.
 *
 * <p>{@link #FUNCTION_MACROS} defines, as DuckDB macros, the Trino JSON functions DuckDB lacks or
 * answers differently: {@code json_extract_scalar} (NULL for an object or array, where DuckDB's
 * {@code json_extract_string} returns its text), {@code json_parse}, {@code json_format},
 * {@code json_size} and {@code is_json_scalar}. {@code json_extract} and {@code json_array_length}
 * are DuckDB's own and already answer as Trino does. {@code regexp_like} is DuckDB's {@code regexp_matches},
 * which also looks for the pattern anywhere in the string. {@code regexp_replace} hides DuckDB's own (still
 * reachable as {@code system.main.regexp_replace}, which the macros here call), which replaces the first match
 * alone unless told otherwise: the macro replaces every match and {@code floci_regexp_replacement} writes Trino's
 * replacement as DuckDB's, {@code $1} as {@code \1} and an escaped {@code \$} as {@code $}. DuckDB takes no
 * replacement that names a group the pattern lacks, so {@code floci_regexp_groups} counts them first. A replacement Trino
 * refuses fails the query only where the pattern matches, as on Trino. It also defines {@code from_iso8601_timestamp},
 * which DuckDB lacks: a cast to {@code TIMESTAMP WITH TIME ZONE}, which reads an ISO 8601 calendar
 * date with an optional time and offset, after giving a time written to the minute its seconds, and
 * truncated to milliseconds, the precision of Trino's result. A value without an offset is read in
 * the session's time zone, which the macros pin to UTC, Athena's: floci-duck's sessions default to
 * UTC only because its container does. {@code with_timezone} is DuckDB's {@code timezone} with its
 * arguments in Trino's order. A zone written as an offset up to fourteen hours ({@code +09:00}), which
 * DuckDB's ICU refuses, is taken off the wall time by arithmetic instead. A wall time a zone has twice, when its clocks go back, is the earlier
 * instant on Trino and the later on DuckDB, so the macro first reads the wall time three hours before
 * and adds the three hours back: that is the earlier instant when it shows the asked wall time, and
 * otherwise DuckDB's own reading stands (a wall time the zone skips is the same instant on both).
 * {@code AT TIME ZONE} and {@code at_timezone} go through a macro named {@code timezone}, the function
 * DuckDB turns the operator into, which hides DuckDB's own (still reachable as
 * {@code system.main.timezone}). DuckDB reads a timestamp without a zone as the zone's wall time; Trino
 * reads it in the session's zone, UTC, and shows that instant in the asked zone, so
 * {@code floci_at_timezone} casts it to a zoned timestamp first. A date is refused as on Trino; a time, which
 * Trino takes, is refused too. A zone written as a literal travels as the type of the result, which
 * {@link #translate} casts that instant to (see below). For a zone that is computed there is no such type, and
 * DuckDB keeps no zone on a value, so the answer of the {@code timezone} macro is the zone's wall time as a
 * zoned timestamp in UTC, an offset ({@code +09:00}) added by arithmetic, which DuckDB's ICU refuses (beside a
 * literal zone it is carried with its instant up to there, see {@link #withMixedZonesPaired}):
 * {@code date}, {@code hour} and the like read it as Trino reads its zoned
 * result, the type is Trino's, and zone {@code UTC} is exact, while any other zone shows as UTC and the
 * instant is off by its offset.
 * {@code to_iso8601} writes a date as it is, a timestamp with milliseconds and a zoned timestamp with
 * a {@code Z} after them: the session is UTC and DuckDB keeps no zone on a value. A zone travels as the
 * value's type instead, one of floci-duck's zoned timestamp types ({@link ZonedTimestampTypes}), which
 * {@link #translate} casts a value written with a literal zone to: {@code to_iso8601} reads the zone from
 * that type, and {@code floci_to_iso8601_zoned} writes the zone's wall time and its offset, {@code Z} when
 * that is zero, as Trino does. For a zone that is computed, {@link #translate} hands the zone over where the
 * argument itself names it; such a value that reaches {@code to_iso8601} through a column is still written
 * in UTC, and so is one whose zone is off UTC by a fraction of a minute, as zones were before standard time.
 * {@code floci_date} and {@code floci_try_date} are the cast to {@code DATE}, which reads a value of a zoned
 * type on the zone's calendar, as Trino does, and which those types have no cast of their own for.
 * {@code floci_zone_add} adds an interval of months or years to an instant on a zone's wall time, as Trino adds
 * one to a zoned value: where the sum is a wall time the zone has twice it keeps the offset the value had, and
 * one the zone skips is moved forward.
 * {@code floci_date_part}, {@code floci_date_trunc} and {@code floci_varchar} are {@code date_part},
 * {@code date_trunc} and the cast to {@code VARCHAR} for a value of a zoned type, read on the zone's clock, and
 * DuckDB's own for any other value. {@code to_iso8601} and {@code with_timezone} refuse an argument of a type
 * Trino has no such function for, which DuckDB would otherwise cast. {@code date_diff} is a macro over
 * DuckDB's {@code date_sub}, which counts the whole units between two values as Trino does, where DuckDB's own
 * {@code date_diff}, which the macro hides (still reachable as {@code system.main.date_diff}), counts the
 * unit boundaries between them. Trino cuts a timestamp to milliseconds before it counts, whatever its precision,
 * so the macro does too ({@code floci_millis}), on each value in the type the two share, which a {@code CASE} of
 * both gives it: an untyped NULL or a text beside a date is then a date, as {@code date_sub} alone would read
 * it. Two dates are refused a unit shorter than a day, as on Trino. DuckDB keeps
 * macros and views apart, so a Glue table named like one of them still gets its view.
 *
 * <p>{@link #translate} rewrites, outside string literals, quoted identifiers and comments:
 * <ul>
 *   <li>the target type of every {@code CAST} and {@code TRY_CAST}: {@code ARRAY<T>} and
 *       {@code ARRAY(T)} become {@code T[]}, {@code MAP<K, V>} becomes {@code MAP(K, V)} and
 *       {@code ROW(name T, ...)} becomes {@code STRUCT(name T, ...)}, an unnamed field taking the
 *       name {@code field<n>}, so {@code CAST(json_parse(col) AS ARRAY<JSON>)} parses;</li>
 *   <li>a literal JSON path given to {@code json_extract_scalar}, {@code json_extract} or
 *       {@code json_size}, from Trino's JSONPath into a JSON Pointer, which DuckDB also takes and
 *       which can name any member, a bracketed {@code ["a\"b"]} included. A path with a wildcard
 *       keeps its JSONPath form, and the macros still turn a computed path's bracketed members
 *       ({@code $["a b"]}) into DuckDB's {@code $."a b"}.</li>
 *   <li>{@code date_parse(string, format)} with a literal MySQL-style format, into DuckDB's {@code strptime} with
 *       the format's specifiers spelled as DuckDB does ({@code %i} for minutes is {@code %M}, {@code %M} for the
 *       month name is {@code %B}, ...), cut to milliseconds.</li>
 *   <li>a multi-argument {@code UNNEST} source, which DuckDB's one-argument {@code unnest} rejects, into a
 *       lateral subquery holding one {@code unnest} per array (see {@link #multiArgumentUnnest}).</li>
 *   <li>{@code extract(dow FROM x)}, into DuckDB's {@code isodow} (see {@link #withIsoWeekdays});</li>
 *   <li>a {@code with_timezone} or {@code from_iso8601_timestamp} that names its zone in a literal, into a
 *       cast of it to that zone's type (see {@link #withZoneTypes});</li>
 *   <li>an {@code at_timezone} or {@code AT TIME ZONE} that names its zone in a literal, into a cast of its
 *       operand's instant to that zone's type (see {@link #withZonedAtTimeZone});</li>
 *   <li>in a statement with such a cast, what reads a value on its zone's clock, {@code hour(x)},
 *       {@code date_trunc} and a cast to {@code DATE} or {@code VARCHAR} among them, into the macro that reads a
 *       zoned type (see {@link #zonedRead});</li>
 *   <li>in such a statement too, the value compared with a subquery's rows, into its instant (see
 *       {@link #withInstantComparisons}), and the default of a {@code lag} or a {@code lead}, into one of the
 *       type its value has (see {@link #neighbourDefault});</li>
 *   <li>a {@code to_iso8601} whose argument is {@code with_timezone}, {@code from_iso8601_timestamp},
 *       {@code at_timezone} or {@code AT TIME ZONE} itself, into a call that is also given the zone (see
 *       {@link #zonedToIso8601}).</li>
 * </ul>
 *
 * <p>It also reads a query string's statement, by the same lexical rules, for
 * {@code StartQueryExecution}: where it ends ({@link #holdsSeveralStatements} and {@link #recordedForm})
 * and its {@code ?} placeholders ({@link #bindParameters}).
 */
final class TrinoSqlCompatibility {

    private static final String DUCKDB_REGEXP_REPLACE = "system.main.regexp_replace";
    private static final String JSON_PATH =
            DUCKDB_REGEXP_REPLACE + "(p, '\\[\\s*\"([^\"]*)\"\\s*\\]', '.\"\\1\"', 'g')";
    private static final String ISO_8601_MILLIS = "%Y-%m-%dT%H:%M:%S.%g";
    private static final String PLAIN_TIMESTAMP_TYPES = "'TIMESTAMP', 'TIMESTAMP_S', 'TIMESTAMP_MS', 'TIMESTAMP_NS'";
    private static final String ZONED_TIMESTAMP_TYPE = "'TIMESTAMP WITH TIME ZONE'";
    private static final String WALL_TIME = "CAST(t AS TIMESTAMP)";
    private static final String DUCKDB_TIMEZONE = "system.main.timezone";
    private static final String EARLIER_INSTANT =
            DUCKDB_TIMEZONE + "(z, " + WALL_TIME + " - INTERVAL 3 HOUR) + INTERVAL 3 HOUR";
    private static final String INSTANT = "CAST(i AS TIMESTAMP WITH TIME ZONE)";
    private static final String ZONE_OFFSET = "floci_zone_offset(z, " + INSTANT + ")";
    /**
     * The units shorter than a day. A difference is counted in them by the instants alone: on a zone's clock an
     * hour that a clock change repeats would count as none. Two dates have no difference in them.
     */
    private static final String ELAPSED_UNITS = "'hour', 'minute', 'second', 'millisecond'";
    /**
     * The two values of {@code floci_date_diff} as instants cut to milliseconds, which Trino counts between, a
     * plain timestamp or a date read as UTC. They are written as they are, not through {@link #let}: one of the
     * two would sit inside the other's lambda, where DuckDB refuses a subquery.
     */
    private static final String INSTANT_A = "date_trunc('millisecond', CAST(a AS TIMESTAMP WITH TIME ZONE))";
    private static final String INSTANT_B = "date_trunc('millisecond', CAST(b AS TIMESTAMP WITH TIME ZONE))";
    private static final String HAS_ZONE_TYPE = "floci_is_zone_type(typeof(t))";
    private static final String TYPE_NAME =
            "(CASE WHEN " + HAS_ZONE_TYPE + " THEN 'timestamp with time zone' ELSE lower(typeof(t)) END)";
    private static final String VALUE_INSTANT = "CAST(floci_v AS TIMESTAMP WITH TIME ZONE)";
    private static final String VALUE_ZONE = "floci_type_zone(typeof(floci_v))";
    private static final String ZONE_DATE = "floci_zone_date(" + VALUE_INSTANT + ", typeof(floci_v))";
    private static final String ZONED_VALUE = VALUE_INSTANT + ", " + VALUE_ZONE;
    /**
     * Whether the value a macro reads by {@link #let} has a zone's type. Written out, a window function whose
     * argument is moved to a zone would stand in the macro more than once, which DuckDB fails on.
     */
    private static final String ZONED = "floci_is_zone_type(typeof(floci_v))";
    private static final String NAMED_ZONE_OFFSET = "CAST(epoch(" + DUCKDB_TIMEZONE
            + "(CASE WHEN floci_offset_seconds(z) IS NULL THEN z ELSE 'UTC' END, i)) - epoch(" + DUCKDB_TIMEZONE
            + "('UTC', i)) AS BIGINT)";

    /** One part of a Trino replacement: an escaped character, a group reference, plain text, or a stray one. */
    private static final String REPLACEMENT_PART = "(?s)\\\\.|\\$\\d+|\\$\\{|[^\\\\$]+|.";

    /** A character class of a pattern whose escapes are taken out: a {@code ]} that comes first does not end it. */
    private static final String CHARACTER_CLASS = "\\[\\^?\\]?(?:\\[:\\^?\\w+:\\]|[^\\]])*\\]";

    /**
     * What starts the message of a replacement Trino refuses, which {@code chr(1)} ends. It stands in the replacement
     * and so reaches the result only where the pattern matches: Trino reads a replacement no sooner than that.
     */
    private static final String REPLACEMENT_ERROR = "(chr(1) || 'floci_regexp_error:')";

    /** DuckDB's date and time types that hold no zone, which its zoned timestamp type would otherwise stand in for. */
    private static final List<String> UNZONED_TYPES = List.of("DATE", "TIMESTAMP", "TIMESTAMP_S", "TIMESTAMP_MS",
            "TIMESTAMP_NS");

    /** Sets a query's session to UTC, Athena's own zone whatever the engine version. */
    static final String SESSION_TIME_ZONE = "SET TimeZone = 'UTC';\n";

    static final String FUNCTION_MACROS = SESSION_TIME_ZONE + String.join("\n",
            "CREATE OR REPLACE MACRO json_extract_scalar(j, p) AS CASE WHEN json_type(json_extract(j, "
                    + JSON_PATH + ")) IN ('OBJECT', 'ARRAY') THEN NULL ELSE json_extract_string(j, " + JSON_PATH
                    + ") END;",
            "CREATE OR REPLACE MACRO json_parse(s) AS json(s);",
            "CREATE OR REPLACE MACRO json_format(j) AS CAST(json(j) AS VARCHAR);",
            // How many elements a JSON array has, or members an object; 0 for a scalar.
            "CREATE OR REPLACE MACRO floci_json_count(j) AS CAST(CASE WHEN j IS NULL THEN NULL"
                    + " WHEN json_type(j) = 'ARRAY' THEN json_array_length(j)"
                    + " WHEN json_type(j) = 'OBJECT' THEN len(json_keys(j)) ELSE 0 END AS BIGINT);",
            "CREATE OR REPLACE MACRO json_size(j, p) AS floci_json_count(json_extract(j, " + JSON_PATH + "));",
            // DuckDB's own cardinality takes a map alone, and no function that counts without a conversion binds for
            // both an array and a map, so the value is counted as JSON. Trino takes nothing but those two.
            "CREATE OR REPLACE MACRO cardinality(x) AS CASE WHEN typeof(x) LIKE '%]' OR typeof(x) LIKE 'MAP(%'"
                    + " OR typeof(x) = '\"NULL\"' THEN " + let("floci_v", "to_json(x)", "floci_json_count(floci_v)")
                    + " ELSE error('Unexpected parameters (' || typeof(x) || ') for function cardinality') END;",
            "CREATE OR REPLACE MACRO is_json_scalar(j) AS json_type(json(j)) NOT IN ('OBJECT', 'ARRAY');",
            "CREATE OR REPLACE MACRO regexp_like(s, p) AS regexp_matches(s, p);",
            "CREATE OR REPLACE MACRO floci_regexp_error(m) AS " + REPLACEMENT_ERROR
                    + " || replace(m, '\\', '\\\\') || chr(1);",
            // An escape or a character class can hold a parenthesis that opens no group, and (? opens one only by a name.
            "CREATE OR REPLACE MACRO floci_regexp_groups(p) AS " + let("floci_u", DUCKDB_REGEXP_REPLACE + "("
                    + DUCKDB_REGEXP_REPLACE + "(p, '(?s)\\\\Q.*?(?:\\\\E|$)|\\\\.', '_', 'g'), '"
                    + CHARACTER_CLASS + "', '_', 'g')",
                    "len(regexp_extract_all(floci_u, '\\(')) - len(regexp_extract_all(floci_u, '\\(\\?'))"
                            + " + len(regexp_extract_all(floci_u, '\\(\\?P?<'))") + ";",
            // The digits after a $ name the longest group number the pattern has; the rest of them is text.
            "CREATE OR REPLACE MACRO floci_regexp_group(d, n) AS " + withRead(List.of("d", "n"),
                    let("floci_k", "coalesce(list_max(list_filter(range(1, len(floci_d) + 1), lambda floci_e:"
                                    + " TRY_CAST(floci_d[1:floci_e] AS BIGINT) <= floci_n)), 0)",
                            "CASE WHEN floci_k = 0 THEN floci_regexp_error('INVALID_FUNCTION_ARGUMENT: Illegal"
                                    + " replacement sequence: unknown group ' || floci_d[1])"
                                    + " WHEN CAST(floci_d[1:floci_k] AS BIGINT) > 9 THEN floci_regexp_error("
                                    + "'NOT_SUPPORTED: A group past 9 in a replacement is not bridged: $'"
                                    + " || floci_d[1:floci_k])"
                                    + " ELSE '\\' || CAST(floci_d[1:floci_k] AS BIGINT) || floci_d[floci_k + 1:] END"))
                    + ";",
            "CREATE OR REPLACE MACRO floci_regexp_replacement(n, r) AS " + withRead(List.of("n", "r"),
                    "array_to_string(list_transform(regexp_extract_all(floci_r, '" + REPLACEMENT_PART
                            + "'), lambda floci_t: CASE"
                            + " WHEN floci_t = '${' THEN floci_regexp_error('NOT_SUPPORTED: A named group in a"
                            + " replacement is not bridged: ' || floci_r)"
                            + " WHEN floci_t IN ('$', '\\')"
                            + " THEN floci_regexp_error('INVALID_FUNCTION_ARGUMENT: Illegal replacement sequence: '"
                            + " || floci_r)"
                            + " WHEN floci_t[1] = '$' THEN floci_regexp_group(floci_t[2:], floci_n)"
                            + " WHEN floci_t[1] = '\\' AND floci_t <> '\\\\' THEN floci_t[2]"
                            + " ELSE floci_t END), '')") + ";",
            "CREATE OR REPLACE MACRO regexp_replace(s, p) AS " + DUCKDB_REGEXP_REPLACE + "(s, p, '', 'g'),"
                    + " (s, p, r) AS " + let("floci_v",
                            DUCKDB_REGEXP_REPLACE + "(s, p, floci_regexp_replacement(floci_regexp_groups(p), r), 'g')",
                            "CASE WHEN contains(floci_v, " + REPLACEMENT_ERROR + ") THEN error(split_part(split_part("
                                    + "floci_v, " + REPLACEMENT_ERROR + ", 2), chr(1), 1)) ELSE floci_v END") + ";",
            "CREATE OR REPLACE MACRO floci_two_digit_year(t) AS list_transform([t], lambda floci_t:"
                    + " CASE WHEN year(floci_t) = 1969 THEN floci_t + INTERVAL 100 YEAR ELSE floci_t END)[1];",
            "CREATE OR REPLACE MACRO from_iso8601_timestamp(s) AS date_trunc('millisecond', CAST("
                    + DUCKDB_REGEXP_REPLACE + "(s, "
                    + "'^(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2})($|[Z+-])', '\\1:00\\2')"
                    + " AS TIMESTAMP WITH TIME ZONE));",
            "CREATE OR REPLACE MACRO floci_offset_seconds(z) AS CASE"
                    + " WHEN regexp_full_match(z, '[+-](0\\d|1[0-3]):[0-5]\\d|[+-]14:00')"
                    + " THEN (CASE WHEN substr(z, 1, 1) = '-' THEN -1 ELSE 1 END)"
                    + " * (TRY_CAST(substr(z, 2, 2) AS BIGINT) * 3600 + TRY_CAST(substr(z, 5, 2) AS BIGINT) * 60) END;",
            "CREATE OR REPLACE MACRO floci_zone_offset(z, i) AS coalesce(floci_offset_seconds(z), CASE WHEN "
                    + NAMED_ZONE_OFFSET + " % 60 <> 0 THEN 0 ELSE " + NAMED_ZONE_OFFSET + " END);",
            "CREATE OR REPLACE MACRO floci_iso8601_zone(s) AS coalesce(nullif(regexp_extract(s, "
                    + "'T[^+-]*([+-]\\d{2}:\\d{2})$', 1), ''), 'UTC');",
            "CREATE OR REPLACE MACRO floci_to_iso8601_zoned(i, z) AS strftime(" + INSTANT + " + to_seconds("
                    + ZONE_OFFSET + "), '" + ISO_8601_MILLIS + "') || CASE WHEN " + ZONE_OFFSET + " = 0 THEN 'Z'"
                    + " ELSE (CASE WHEN " + ZONE_OFFSET + " < 0 THEN '-' ELSE '+' END) || printf('%02d:%02d', abs("
                    + ZONE_OFFSET + ") // 3600, abs(" + ZONE_OFFSET + ") % 3600 // 60) END;",
            "CREATE OR REPLACE MACRO floci_type_zone(n) AS replace(replace(replace(replace(replace(replace("
                    + "substr(n, 6), '__', chr(1)), '_s', '/'), '_m', '-'), '_p', '+'), '_c', ':'), chr(1), '_');",
            "CREATE OR REPLACE MACRO floci_is_zone_type(n) AS lower(substr(n, 1, 5)) = 'tstz_';",
            "CREATE OR REPLACE MACRO floci_zone_date(i, n) AS CAST(CAST(i + to_seconds("
                    + "floci_zone_offset(floci_type_zone(rtrim(n, '[]')), i)) AS TIMESTAMP) AS DATE);",
            "CREATE OR REPLACE MACRO floci_date(t) AS " + let("floci_v", "t", "CASE WHEN " + ZONED
                    + " THEN " + ZONE_DATE + " ELSE CAST(floci_v AS DATE) END") + ";",
            "CREATE OR REPLACE MACRO floci_try_date(t) AS " + let("floci_v", "t", "CASE WHEN " + ZONED
                    + " THEN " + ZONE_DATE + " ELSE TRY_CAST(floci_v AS DATE) END") + ";",
            "CREATE OR REPLACE MACRO floci_zone_time(i, z) AS i + to_seconds(floci_zone_offset(z, i));",
            "CREATE OR REPLACE MACRO floci_zone_part(p, i, z) AS " + withInstantAndZone(
                    let("floci_o", "floci_zone_offset(floci_z, floci_i)", "CASE p WHEN 'timezone_hour' THEN floci_o // 3600"
                            + " WHEN 'timezone_minute' THEN floci_o % 3600 // 60"
                            + " ELSE date_part(p, floci_i + to_seconds(floci_o)) END")) + ";",
            "CREATE OR REPLACE MACRO floci_date_part(p, t) AS " + let("floci_v", "t", "CASE WHEN "
                    + ZONED + " THEN floci_zone_part(p, " + ZONED_VALUE
                    + ") ELSE date_part(p, floci_v) END") + ";",
            "CREATE OR REPLACE MACRO floci_zone_text(i, z) AS " + withInstantAndZone(
                    let("floci_w", "floci_zone_time(floci_i, floci_z)", "strftime(floci_w, CASE"
                            + " WHEN microsecond(floci_w) % 1000 = 0 THEN '%Y-%m-%d %H:%M:%S.%g '"
                            + " ELSE '%Y-%m-%d %H:%M:%S.%f ' END) || floci_z")) + ";",
            "CREATE OR REPLACE MACRO floci_varchar(t) AS " + let("floci_v", "t", "CASE WHEN " + ZONED
                    + " AND typeof(floci_v) NOT LIKE '%]' THEN floci_zone_text(" + ZONED_VALUE
                    + ") ELSE CAST(floci_v AS VARCHAR) END") + ";",
            "CREATE OR REPLACE MACRO with_timezone(t, z) AS CASE"
                    + " WHEN typeof(t) NOT IN (" + PLAIN_TIMESTAMP_TYPES + ", 'DATE', '\"NULL\"')"
                    + " THEN error('FUNCTION_NOT_FOUND: Unexpected parameters (' || " + TYPE_NAME
                    + " || ', varchar) for function with_timezone."
                    + " Expected: with_timezone(timestamp(p), varchar(x))')"
                    + " WHEN floci_offset_seconds(z) IS NOT NULL"
                    + " THEN " + DUCKDB_TIMEZONE + "('UTC', " + WALL_TIME + ") - to_seconds(floci_offset_seconds(z))"
                    + " WHEN " + DUCKDB_TIMEZONE + "(z, " + EARLIER_INSTANT + ") = " + WALL_TIME
                    + " THEN " + EARLIER_INSTANT
                    + " ELSE " + DUCKDB_TIMEZONE + "(z, " + WALL_TIME + ") END;",
            "CREATE OR REPLACE MACRO floci_trunc_start(w, o, z) AS CASE WHEN floci_zone_time(w - o, z) = w"
                    + " THEN w - o ELSE with_timezone(CAST(w AS TIMESTAMP), z) END;",
            "CREATE OR REPLACE MACRO floci_trunc_shift(p, i, z) AS " + withInstantAndZone(
                    let("floci_o", "to_seconds(floci_zone_offset(floci_z, floci_i))",
                            let("floci_w", "date_trunc(p, floci_i + floci_o)",
                                    "floci_trunc_start(floci_w, floci_o, floci_z) - floci_i"))) + ";",
            "CREATE OR REPLACE MACRO floci_zone_add(i, z, n) AS " + withRead(List.of("i", "z", "n"),
                    let("floci_o", "to_seconds(floci_zone_offset(floci_z, floci_i))",
                            "floci_trunc_start(floci_i + floci_o + floci_n, floci_o, floci_z)")) + ";",
            "CREATE OR REPLACE MACRO floci_zone_trunc(p, t) AS " + let("floci_t", "t", "floci_t + floci_trunc_shift(p, "
                    + "CAST(floci_t AS TIMESTAMP WITH TIME ZONE), floci_type_zone(typeof(floci_t)))") + ";",
            "CREATE OR REPLACE MACRO floci_date_trunc(p, t) AS " + let("floci_v", "t", "CASE WHEN " + ZONED
                    + " THEN floci_zone_trunc(p, floci_v)"
                    + " WHEN FALSE THEN floci_v ELSE date_trunc(p, floci_v) END") + ";",
            "CREATE OR REPLACE MACRO floci_plus(v, n) AS " + sum("floci_v + floci_n") + ";",
            "CREATE OR REPLACE MACRO floci_plus_months(v, n) AS " + sum("floci_v + (floci_zone_add(" + ZONED_VALUE
                    + ", floci_n) - " + VALUE_INSTANT + ")") + ";",
            "CREATE OR REPLACE MACRO floci_millis(t) AS " + let("floci_v", "t", "CASE"
                    + " WHEN typeof(floci_v) IN ('DATE', 'TIME') THEN floci_v"
                    + " ELSE floci_v - to_microseconds(microsecond(floci_v) % 1000) END") + ";",
            "CREATE OR REPLACE MACRO date_diff(p, a, b) AS CASE WHEN typeof(a) = 'DATE' AND typeof(b) = 'DATE'"
                    + " AND lower(p) IN (" + ELAPSED_UNITS + ") THEN CASE WHEN a IS NOT NULL AND b IS NOT NULL"
                    + " THEN error('INVALID_FUNCTION_ARGUMENT: ''' || lower(p) || ''' is not a valid DATE field') END"
                    + " ELSE date_sub(p, floci_millis(CASE WHEN FALSE THEN b ELSE a END),"
                    + " floci_millis(CASE WHEN FALSE THEN a ELSE b END)) END;",
            "CREATE OR REPLACE MACRO floci_date_diff(p, a, b) AS CASE"
                    + " WHEN NOT (floci_is_zone_type(typeof(a)) OR floci_is_zone_type(typeof(b))"
                    + " OR typeof(a) = " + ZONED_TIMESTAMP_TYPE + " OR typeof(b) = " + ZONED_TIMESTAMP_TYPE + ")"
                    + " THEN date_diff(p, a, b)"
                    + " WHEN floci_is_zone_type(typeof(a)) AND lower(p) NOT IN (" + ELAPSED_UNITS + ")"
                    + " THEN date_sub(p, floci_zone_time(" + INSTANT_A + ", floci_type_zone(typeof(a))), "
                    + "floci_zone_time(" + INSTANT_B + ", floci_type_zone(typeof(a))))"
                    + " ELSE date_sub(p, " + INSTANT_A + ", " + INSTANT_B + ") END;",
            "CREATE OR REPLACE MACRO floci_instant_of" + byZonedType("t", "t", "CAST(t AS TIMESTAMP WITH TIME ZONE)")
                    + ";",
            "CREATE OR REPLACE MACRO floci_instant(t) AS " + let("floci_t", "t", "floci_instant_of(floci_t)") + ";",
            "CREATE OR REPLACE MACRO floci_default_of" + byZonedType("v, d", "d",
                    "CASE WHEN FALSE THEN v ELSE CAST(d AS TIMESTAMP WITH TIME ZONE) END") + ";",
            "CREATE OR REPLACE MACRO floci_default(v, d) AS list_transform(list_zip([v], [d]), lambda floci_p:"
                    + " floci_default_of(floci_p[1], floci_p[2]))[1];",
            "CREATE OR REPLACE MACRO floci_at_timezone(t, z) AS " + let("floci_t", "t", "CASE"
                    + " WHEN typeof(floci_t) IN ('TIME', 'TIME WITH TIME ZONE')"
                    + " THEN error('NOT_SUPPORTED: AT TIME ZONE is not bridged for a time value')"
                    + " WHEN typeof(floci_t) NOT IN (" + PLAIN_TIMESTAMP_TYPES + ", " + ZONED_TIMESTAMP_TYPE
                    + ", '\"NULL\"') AND NOT floci_is_zone_type(typeof(floci_t))"
                    + " THEN error('TYPE_MISMATCH: Type of value must be a time or timestamp with or without"
                    + " time zone (actual ' || lower(typeof(floci_t)) || ')')"
                    + " WHEN " + DUCKDB_TIMEZONE + "(CASE WHEN floci_offset_seconds(z) IS NULL THEN z ELSE 'UTC' END,"
                    + " TIMESTAMP '2000-01-01 00:00:00') IS NULL THEN NULL"
                    + " ELSE CAST(floci_t AS TIMESTAMP WITH TIME ZONE) END") + ";",
            "CREATE OR REPLACE MACRO timezone(z, t) AS " + DUCKDB_TIMEZONE + "('UTC', " + DUCKDB_TIMEZONE
                    + "(CASE WHEN floci_offset_seconds(z) IS NULL THEN z ELSE 'UTC' END, floci_at_timezone(t, 'UTC')))"
                    + " + to_seconds(coalesce(floci_offset_seconds(z), 0));",
            "CREATE OR REPLACE MACRO at_timezone(t, z) AS timezone(z, t);",
            "CREATE OR REPLACE MACRO floci_zoned(t) AS " + let("floci_v", "t", "CASE WHEN floci_v IS NULL THEN NULL"
                    + " ELSE struct_pack(i := " + VALUE_INSTANT + ", z := CASE WHEN " + ZONED + " THEN " + VALUE_ZONE
                    + " ELSE 'UTC' END) END") + ";",
            "CREATE OR REPLACE MACRO floci_zoned_at(t, z) AS " + let("floci_v", "struct_pack(t := t, z := z)",
                    let("floci_i", "floci_at_timezone(struct_extract(floci_v, 't'), struct_extract(floci_v, 'z'))",
                            "CASE WHEN floci_i IS NULL THEN NULL ELSE struct_pack(i := floci_i,"
                                    + " z := struct_extract(floci_v, 'z')) END")) + ";",
            "CREATE OR REPLACE MACRO floci_zoned_add(v, n) AS " + withRead(List.of("v", "n"), "CASE WHEN floci_v IS NULL"
                    + " OR floci_n IS NULL THEN NULL ELSE struct_pack(i := CASE WHEN date_part('year', floci_n) = 0"
                    + " AND date_part('month', floci_n) = 0 THEN struct_extract(floci_v, 'i') + floci_n"
                    + " ELSE floci_zone_add(struct_extract(floci_v, 'i'), struct_extract(floci_v, 'z'), floci_n) END,"
                    + " z := struct_extract(floci_v, 'z')) END") + ";",
            "CREATE OR REPLACE MACRO floci_zoned_iso8601(v) AS " + let("floci_v", "v",
                    "floci_to_iso8601_zoned(struct_extract(floci_v, 'i'), struct_extract(floci_v, 'z'))") + ";",
            "CREATE OR REPLACE MACRO floci_zoned_time(v) AS " + let("floci_v", "v",
                    "timezone(struct_extract(floci_v, 'z'), struct_extract(floci_v, 'i'))") + ";",
            "CREATE OR REPLACE MACRO floci_zoned_instant(v) AS struct_extract(v, 'i');",
            "CREATE OR REPLACE MACRO floci_zoned_date_trunc(p, v) AS " + let("floci_v", "v", "CASE WHEN floci_v IS NULL"
                    + " THEN NULL ELSE struct_pack(i := struct_extract(floci_v, 'i') + floci_trunc_shift(p,"
                    + " struct_extract(floci_v, 'i'), struct_extract(floci_v, 'z')), z := struct_extract(floci_v, 'z')) END")
                    + ";",
            "CREATE OR REPLACE MACRO floci_zoned_nullif(v, w) AS " + let("floci_v", "struct_pack(v := v, w := w)",
                    "CASE WHEN struct_extract(struct_extract(floci_v, 'v'), 'i')"
                    + " = struct_extract(struct_extract(floci_v, 'w'), 'i') THEN NULL"
                    + " ELSE struct_extract(floci_v, 'v') END") + ";",
            "CREATE OR REPLACE MACRO floci_zoned_greatest(l) AS " + furthest(">") + ";",
            "CREATE OR REPLACE MACRO floci_zoned_least(l) AS " + furthest("<") + ";",
            "CREATE OR REPLACE MACRO to_iso8601(t) AS " + let("floci_v", "t", "CASE"
                    + " WHEN typeof(floci_v) = 'DATE' THEN strftime(CAST(floci_v AS DATE), '%Y-%m-%d')"
                    + " WHEN " + ZONED + " THEN floci_to_iso8601_zoned(floci_v, " + VALUE_ZONE + ")"
                    + " WHEN typeof(floci_v) = " + ZONED_TIMESTAMP_TYPE
                    + " THEN strftime(" + VALUE_INSTANT + ", '" + ISO_8601_MILLIS + "') || 'Z'"
                    + " WHEN typeof(floci_v) IN (" + PLAIN_TIMESTAMP_TYPES + ", '\"NULL\"')"
                    + " THEN strftime(CAST(floci_v AS TIMESTAMP), '" + ISO_8601_MILLIS + "')"
                    + " ELSE error('FUNCTION_NOT_FOUND: Unexpected parameters (' || lower(typeof(floci_v))"
                    + " || ') for function to_iso8601. Expected: to_iso8601(date),"
                    + " to_iso8601(timestamp(p) with time zone), to_iso8601(timestamp(p))') END") + ";",
            "");

    private static final List<String> CAST_FUNCTIONS = List.of("TRY_CAST", "CAST");
    private static final List<String> PATH_FUNCTIONS = List.of("JSON_EXTRACT_SCALAR", "JSON_EXTRACT", "JSON_SIZE");
    private static final String DATE_PARSE = "DATE_PARSE";
    private static final String DATE = "DATE";
    private static final String DATE_TRUNC = "DATE_TRUNC";
    private static final String EXTRACT = "EXTRACT";
    /**
     * The functions that read a field of a date and time which its zone changes, each named as DuckDB's
     * {@code date_part} names the field. {@code second} and {@code millisecond} are the same in every zone.
     */
    private static final List<String> ZONED_FIELDS = List.of("YEAR", "QUARTER", "MONTH", "WEEK", "DAY", "HOUR",
            "MINUTE", "TIMEZONE_HOUR", "TIMEZONE_MINUTE");
    /** The fields {@code extract} reads too, which DuckDB has no function named like. */
    private static final Set<String> ZONED_EXTRACT_FIELDS = Set.of("ISODOW", "DOY");
    private static final String DOW = "DOW";
    private static final Pattern VARCHAR_TYPE = Pattern.compile("(?i)VARCHAR\\s*(?:\\(\\s*\\d+\\s*\\))?");
    /** Words after which a name with a column list is a table's or an alias's, so {@code date (...)} is no call. */
    private static final Set<String> RELATION_KEYWORDS = Set.of("INTO", "TABLE", "EXISTS", "AS");
    /** A table in a {@code FROM} clause, up to where its alias would follow. */
    private static final Pattern RELATION_BEFORE_ALIAS = Pattern.compile(
            "(?is)(?:\\b(?:FROM|JOIN)\\s+|,\\s*)((?:\"(?:[^\"]|\"\")*\"|\\w+)(?:\\s*\\.\\s*(?:\"(?:[^\"]|\"\")*\"|\\w+))*)$");
    /** A window's sort key, and the direction and place of NULLs after it. */
    private static final Pattern SORT_KEY = Pattern.compile("(?is)(.*?)((?:\\s*(?<![.\\w])(?:ASC|DESC))?"
            + "(?:\\s*(?<![.\\w])NULLS\\s+(?:FIRST|LAST))?\\s*)");
    private static final Pattern ARRAY_TYPE = Pattern.compile("(?is)ARRAY\\s*(?:\\((.*)\\)|<(.*)>)");
    /** Trino's other spelling of an array type, {@code bigint array}. */
    private static final Pattern POSTFIX_ARRAY_TYPE = Pattern.compile("(?is)(.*\\S)\\s*(?<!\\w)ARRAY");
    /** Trino's MySQL-style date format specifiers but {@code %f}, each as DuckDB's {@code strptime} spells it. */
    private static final Map<Character, String> MYSQL_TO_DUCKDB_SPECIFIERS = Map.ofEntries(
            Map.entry('a', "%a"), Map.entry('b', "%b"), Map.entry('c', "%-m"), Map.entry('d', "%d"),
            Map.entry('e', "%-d"), Map.entry('H', "%H"), Map.entry('h', "%I"), Map.entry('I', "%I"),
            Map.entry('i', "%M"), Map.entry('j', "%j"), Map.entry('k', "%-H"), Map.entry('l', "%-I"),
            Map.entry('M', "%B"), Map.entry('m', "%m"), Map.entry('p', "%p"), Map.entry('r', "%I:%M:%S %p"),
            Map.entry('S', "%S"), Map.entry('s', "%S"), Map.entry('T', "%H:%M:%S"), Map.entry('v', "%V"),
            Map.entry('W', "%A"), Map.entry('x', "%G"), Map.entry('Y', "%Y"), Map.entry('y', "%y"),
            Map.entry('%', "%%"));
    /** The specifiers Trino's {@code date_parse} refuses. */
    private static final String REFUSED_DATE_SPECIFIERS = "wUuVXD";
    /** The specifiers that read a part of the date, not of the time of day. */
    private static final String DATE_SPECIFIERS = "abcdejMmvWxYy";
    private static final String TO_ISO8601 = "TO_ISO8601";
    private static final String FROM_ISO8601_TIMESTAMP = "FROM_ISO8601_TIMESTAMP";
    /** The functions whose result Trino shows in a zone their arguments name. */
    private static final List<String> ZONE_PRODUCERS = List.of("WITH_TIMEZONE", FROM_ISO8601_TIMESTAMP);
    private static final Pattern ZONE_NAME = Pattern.compile("[A-Za-z0-9_/+:-]+");
    private static final String UTC = "UTC";
    /**
     * The names Athena shows as {@code UTC}, in any letter case. It refuses {@code Etc/Z}, {@code Etc/Zulu} and
     * {@code Etc/Greenwich}.
     */
    private static final Set<String> UTC_NAMES = Set.of(UTC, "UT", "UCT", "Z", "ZULU", "UNIVERSAL", "GREENWICH",
            "GMT", "GMT0", "ETC/UTC", "ETC/UT", "ETC/UCT", "ETC/UNIVERSAL", "ETC/GMT", "ETC/GMT0");
    private static final String ETC_GMT = "ETC/GMT";
    /** An offset alone or after a name for UTC: {@code +9}, {@code +09}, {@code +09:00} or, alone, {@code +0900}. */
    private static final Pattern ZONE_OFFSET_NAME = Pattern.compile("(?:(ETC/GMT|ETC/UTC|ETC/UT|GMT|UTC|UT)(?![+-]\\d{4}))?"
            + "([+-])(?:(\\d)|(\\d{2})(?::?([0-5]\\d))?)");
    private static final Pattern ISO_8601_OFFSET = Pattern.compile("T[^+-]*([+-]\\d{2}:\\d{2})$");
    private static final String UNNEST = "UNNEST";
    private static final List<String> AS = List.of("AS");
    private static final List<String> FROM = List.of("FROM");
    private static final List<String> ORDER_BY = List.of("ORDER", "BY");
    private static final List<String> RANGE = List.of("RANGE");
    /** Words a window frame's bound follows, so a parenthesis after one opens no call. */
    private static final Set<String> FRAME_KEYWORDS = Set.of("RANGE", "BETWEEN", "AND");
    private static final List<String> INTERVAL = List.of("INTERVAL");
    private static final List<String> SELECT = List.of("SELECT");
    /** The units of an interval that is a length of time, which DuckDB adds to an instant as Athena does. */
    private static final Set<String> ELAPSED_INTERVAL_UNITS = Set.of("DAY", "HOUR", "MINUTE", "SECOND");
    /**
     * The units of an interval that is added on a calendar, the zone's on Athena and UTC's in DuckDB, so the
     * {@code floci_zone_add} macro adds one to the zone's wall time.
     */
    private static final Set<String> CALENDAR_INTERVAL_UNITS = Set.of("YEAR", "MONTH");
    /** A number as DuckDB reads one: {@code 2}, {@code 1.5}, {@code .5}, {@code 2.}, {@code 1.0E-4}. */
    private static final Pattern NUMBER = Pattern.compile("(?:\\d[\\d_]*\\.?[\\d_]*|\\.\\d[\\d_]*)(?:[eE][+-]?\\d+)?");
    private static final List<String> GROUP_BY = List.of("GROUP", "BY");
    private static final List<String> AT_TIME_ZONE = List.of("AT", "TIME", "ZONE");
    private static final String AT_TIMEZONE = "AT_TIMEZONE";
    private static final String FLOCI_ZONED_TIME = "FLOCI_ZONED_TIME";
    private static final String FLOCI_ZONED = "FLOCI_ZONED";
    /** The functions whose value is one of their arguments, which DuckDB gives the type of all of them. */
    private static final Set<String> MERGING_CALLS = Set.of("COALESCE", "IF", "GREATEST", "LEAST");
    private static final Set<String> QUERY_KEYWORDS = Set.of("SELECT", "WITH", "VALUES", "TABLE");
    /** What gives one of several values: {@code CASE} and the {@link #MERGING_CALLS}. */
    private static final Set<String> MERGING = Stream.concat(Stream.of("CASE"), MERGING_CALLS.stream())
            .collect(Collectors.toUnmodifiableSet());
    /** The {@link #MERGING_CALLS} that compare their arguments, which is by instant. */
    private static final Set<String> COMPARING_CALLS = Set.of("GREATEST", "LEAST");
    private static final String NULLIF = "NULLIF";
    private static final Pattern POSITION = Pattern.compile("\\d{1,4}");
    /** The words that end the expressions of a {@code GROUP BY}. */
    private static final Set<String> GROUP_BY_END = Set.of("HAVING", "WINDOW", "ORDER", "LIMIT", "OFFSET", "FETCH",
            "UNION", "INTERSECT", "EXCEPT");
    /** The words after a value that is compared, and those before one. */
    private static final Set<String> COMPARED_BEFORE = Set.of("IN", "BETWEEN", "NOT", "IS");
    private static final Set<String> COMPARED_AFTER = Set.of("BETWEEN", "AND", "WHEN");
    /** The words that an expression in parentheses can follow, where any other is the name of a call. */
    private static final Set<String> BEFORE_PARENTHESES = Set.of("AND", "OR", "NOT", "ON", "WHERE", "HAVING", "SELECT",
            "DISTINCT", "ALL", "BETWEEN", "CASE", "WHEN", "THEN", "ELSE", "FROM", "BY");
    /** The calls that a macro named {@code floci_zoned_} and theirs stands for when their values carry a zone. */
    private static final Set<String> PAIRED_CALLS = Set.of("GREATEST", "LEAST", DATE_TRUNC, NULLIF);
    /** A function that gives the value of its one argument in one of several rows. */
    private static final ZonePassing ONE_OF_THE_ROWS = new ZonePassing(1, 1, List.of(0));
    /** One that is also given what picks the row. */
    private static final ZonePassing PICKED_ROW = new ZonePassing(2, 2, List.of(0));
    /** One that gives the value of another row or, where there is none, its third argument. */
    private static final ZonePassing OTHER_ROW = new ZonePassing(1, 3, List.of(0, 2));
    /** The functions whose value has the zone of an argument, each with the arguments it takes and those. */
    private static final Map<String, ZonePassing> ZONE_PASSING_CALLS = Map.ofEntries(
            Map.entry(DATE_TRUNC, new ZonePassing(2, 2, List.of(1))), Map.entry(NULLIF, new ZonePassing(2, 2, List.of(0))),
            Map.entry("MAX", ONE_OF_THE_ROWS), Map.entry("MIN", ONE_OF_THE_ROWS),
            Map.entry("ANY_VALUE", ONE_OF_THE_ROWS), Map.entry("ARBITRARY", ONE_OF_THE_ROWS),
            Map.entry("FIRST_VALUE", ONE_OF_THE_ROWS), Map.entry("LAST_VALUE", ONE_OF_THE_ROWS),
            Map.entry("NTH_VALUE", PICKED_ROW), Map.entry("MAX_BY", PICKED_ROW), Map.entry("MIN_BY", PICKED_ROW),
            Map.entry("LAG", OTHER_ROW), Map.entry("LEAD", OTHER_ROW));
    private static final String DATE_DIFF = "DATE_DIFF";
    private static final List<String> TO = List.of("TO");
    /** The words a comparison with each of a subquery's rows is written with. */
    private static final List<String> IN = List.of("IN");
    private static final List<List<String>> ROW_QUANTIFIERS = List.of(IN, List.of("ANY"), List.of("SOME"), List.of("ALL"));
    private static final Set<String> TWO_CHARACTER_COMPARISONS = Set.of("<>", "!=", "<=", ">=");
    private static final List<String> NEIGHBOUR_FUNCTIONS = List.of("LAG", "LEAD");
    private static final String ROW = "ROW";
    private static final String NULL = "NULL";
    /** The zones other than UTC whose types floci-duck casts to one another in one request. */
    static final int CASTABLE_ZONE_TYPES = 32;
    /** The types a literal is written with that {@code AT TIME ZONE} can follow. */
    private static final Set<String> LITERAL_TYPES = Set.of("TIMESTAMP", "TIME", "DATE");
    /** Words that come between a call and its filter or its window, which are part of the value it gives. */
    private static final Set<String> CALL_SUFFIXES = Set.of("OVER", "FILTER");
    /** Words that are no value and name no function, so no operand ends with one or starts with one before a parenthesis. */
    private static final Set<String> NO_VALUE_KEYWORDS = Set.of("SELECT", "DISTINCT", "ALL", "FROM", "WHERE", "BY",
            "AS", "ON", "HAVING", "VALUES", "AND", "OR", "NOT", "IS", "IN", "LIKE", "BETWEEN", "ESCAPE", "WHEN",
            "THEN", "ELSE", "ANY", "SOME", "EXISTS", "JOIN", "USING", "UNION", "INTERSECT", "EXCEPT", "LIMIT", "CASE");
    /** Words that make the text around an {@code AT TIME ZONE} more than its operand or its zone. */
    private static final Set<String> OPERATOR_KEYWORDS = Set.of("AND", "OR", "NOT", "IS", "IN", "LIKE", "BETWEEN",
            "ESCAPE", "CASE", "WHEN", "THEN", "ELSE", "END");
    /** Words that can follow a {@code FROM} source without naming it, so never an alias given without {@code AS}. */
    private static final Set<String> CLAUSE_KEYWORDS = Set.of("WHERE", "ON", "USING", "JOIN", "CROSS", "INNER",
            "LEFT", "RIGHT", "FULL", "NATURAL", "GROUP", "HAVING", "ORDER", "LIMIT", "OFFSET", "FETCH", "UNION",
            "INTERSECT", "EXCEPT", "WINDOW", "WITH");
    private static final Pattern MULTI_WORD_TYPE = Pattern.compile(
            "DOUBLE\\s+PRECISION|(TIMESTAMP|TIME)(\\s*\\(\\s*\\d+\\s*\\))?\\s+WITH(OUT)?\\s+TIME\\s+ZONE",
            Pattern.CASE_INSENSITIVE);
    /** Trino's reserved words that are an expression on their own, so a parameter value, not a name. */
    private static final Set<String> EXPRESSION_KEYWORDS = Set.of("TRUE", "FALSE", "NULL", "CURRENT_DATE",
            "CURRENT_TIME", "CURRENT_TIMESTAMP", "LOCALTIME", "LOCALTIMESTAMP", "CURRENT_USER", "CURRENT_CATALOG",
            "CURRENT_SCHEMA", "CURRENT_PATH");

    private TrinoSqlCompatibility() {
    }

    /**
     * {@code body} with {@code name} standing for {@code value}, which is written once: a macro repeats the text
     * of its argument, so calls inside calls would otherwise grow the query past what DuckDB plans in time.
     */
    private static String let(String name, String value, String body) {
        return "list_transform([" + value + "], lambda " + name + ": " + body + ")[1]";
    }

    /**
     * The body of a macro that adds the interval {@code n} to {@code v}: {@code zoned} for a value of a zone's type,
     * which the sum keeps, and DuckDB's operator for any other.
     */
    private static String sum(String zoned) {
        return withRead(List.of("v", "n"), "CASE WHEN " + ZONED + " THEN " + zoned
                + " WHEN FALSE THEN floci_v ELSE floci_v + floci_n END");
    }

    /**
     * A macro's {@code body} with each of its {@code parameters}, such as {@code n}, as {@code floci_n}. All are read
     * before the first {@link #let}, since an argument that is a window function cannot stand inside its lambda.
     */
    private static String withRead(List<String> parameters, String body) {
        String read = body;
        for (String parameter : parameters.reversed()) {
            read = let("floci_" + parameter, "struct_extract(floci_read, '" + parameter + "')", read);
        }
        return let("floci_read", parameters.stream().map(parameter -> parameter + " := " + parameter)
                .collect(Collectors.joining(", ", "struct_pack(", ")")), read);
    }

    /**
     * The first of the list {@code l} of {@code floci_zoned} values whose instant no other's is {@code further}
     * than, NULL when one of them is, as on Trino.
     */
    private static String furthest(String further) {
        return "list_reduce(l, lambda floci_a, floci_b: CASE WHEN floci_a IS NULL OR floci_b IS NULL THEN NULL"
                + " WHEN struct_extract(floci_b, 'i') " + further + " struct_extract(floci_a, 'i') THEN floci_b"
                + " ELSE floci_a END)";
    }

    /**
     * The overloads of a macro that picks its body by the type of the last of its {@code parameters}:
     * {@code zoned} for DuckDB's zoned timestamp type, which a zone's type is given as, and {@code same} for any
     * other. Each of the {@link #UNZONED_TYPES} is named too, since a date or a timestamp without its own overload
     * would be widened to the zoned one.
     */
    private static String byZonedType(String parameters, String same, String zoned) {
        StringBuilder overloads = new StringBuilder("(" + parameters + ") AS " + same);
        for (String type : UNZONED_TYPES) {
            overloads.append(", (").append(parameters).append(' ').append(type).append(") AS ").append(same);
        }
        return overloads.append(", (").append(parameters).append(" TIMESTAMPTZ) AS ").append(zoned).toString();
    }

    /**
     * A macro's {@code body} with its {@code i} and {@code z} as {@code floci_i} and {@code floci_z}. One name
     * each, not a struct of both: DuckDB takes the field of such a struct for a column in a grouped query.
     */
    private static String withInstantAndZone(String body) {
        return let("floci_i", "i", let("floci_z", "z", body));
    }

    /**
     * {@code sql} with Trino's cast types, literal JSON paths and multi-argument UNNEST in DuckDB's syntax, with
     * each value written with a literal zone, or moved to one, cast to that zone's type, with what such a type
     * cannot do bridged in a statement that names one, and with each {@code to_iso8601} of a value written with
     * any other zone given that zone.
     */
    static String translate(String sql) {
        if (sql == null) {
            return null;
        }
        Set<String> zones = new HashSet<>();
        String written = withZoneTypes(withIsoWeekdays(sql), zones);
        Set<String> moved = new HashSet<>(zones);
        String typed = withZonedAtTimeZone(withMixedZonesPaired(written, zoneTypes(zones) > 0), moved);
        if (zoneTypes(moved) > CASTABLE_ZONE_TYPES) {
            // floci-duck casts between the types of that many zones, and a statement that moves values to more
            // of them most likely mixes them, so its AT TIME ZONE stays with the timezone macro, which needs none.
            typed = written;
            moved = zones;
        }
        String read = typed;
        if (zoneTypes(moved) > 0) {
            read = withZonedReads(withInstantComparisons(withZonedIntervals(typed)));
        } else if (!moved.isEmpty()) {
            // Only UTC is named, which has no type: the fields of such a value are UTC's, as DuckDB reads them,
            // and date_diff alone goes through the macro for a zoned value, as beside any other zone.
            read = withZonedDateDiffs(typed);
        }
        return translateSyntax(withZonedToIso8601(read, false));
    }

    /** How many of {@code zones} have a type of their own, which is every one but UTC. */
    private static long zoneTypes(Set<String> zones) {
        return zones.stream().filter(zone -> !UTC.equals(zone)).count();
    }

    /** {@code sql} with Trino's cast types, literal JSON paths and multi-argument UNNEST in DuckDB's syntax. */
    private static String translateSyntax(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        while (i < sql.length()) {
            int skipped = skipLiteralOrComment(sql, i);
            if (skipped > i) {
                out.append(sql, i, skipped);
                i = skipped;
                continue;
            }
            Rewrite unnest = multiArgumentUnnest(sql, i);
            if (unnest != null) {
                out.append(unnest.text());
                i = unnest.end();
                continue;
            }
            String function = functionAt(sql, i);
            int open = function == null ? -1 : skipSpaceAndComments(sql, i + function.length());
            int close = open < 0 ? -1 : matchingParen(sql, open);
            if (close < 0) {
                out.append(sql.charAt(i));
                i++;
                continue;
            }
            String inner = sql.substring(open + 1, close);
            if (DATE_PARSE.equals(function)) {
                out.append(translateDateParse(inner, sql.substring(i, close + 1)));
                i = close + 1;
                continue;
            }
            out.append(sql, i, open + 1)
                    .append(CAST_FUNCTIONS.contains(function) ? translateCast(inner) : translatePathCall(inner))
                    .append(')');
            i = close + 1;
        }
        return out.toString();
    }

    // ---- the statement a query string holds ----

    /**
     * Whether {@code sql} holds more than one statement: anything but whitespace on both sides of a
     * semicolon, a comment included. Athena (engine v3) rejects such a query at submission, so
     * {@code SELECT 1; -- done} fails as {@code SELECT 1; SELECT 2} does, while {@code SELECT 1;;} and
     * {@code ;SELECT 1} run. A semicolon in a literal, a quoted identifier (backticks included, as in
     * Hive DDL) or a comment separates nothing. Athena reads Hive DDL by the same rules here, so a
     * semicolon after a Hive {@code \'} escape in a literal separates statements on Athena too.
     *
     * <p>Trino ends a block comment at its first {@code *}{@code /}, but DuckDB, which runs the statement,
     * nests them. A query is taken for several statements when either reading finds a second one, so text
     * DuckDB would run as a second statement cannot pass for a comment or a literal here. Athena rejects such a
     * query too, as a syntax error.
     */
    static boolean holdsSeveralStatements(String sql) {
        return sql != null && (bounds(sql, false).several() || bounds(sql, true).several());
    }

    /**
     * {@code sql} as Athena (engine v3) records, returns and runs it: without the whitespace and semicolons
     * around it. {@code SELECT 1 ;\n} and {@code ;SELECT 1} become {@code SELECT 1}, for DDL and DML as for
     * queries. A comment at either end stays, as does a semicolon in a literal. A query holding nothing else
     * is returned as given.
     */
    static String recordedForm(String sql) {
        if (sql == null) {
            return null;
        }
        StatementBounds bounds = bounds(sql, false);
        return bounds.start() >= 0 ? sql.substring(bounds.start(), bounds.end()) : sql;
    }

    /**
     * {@code statement}, in its {@link #recordedForm}, with its {@code ?} placeholders bound to a query's
     * {@code ExecutionParameters}, as Athena (engine v3) binds them.
     *
     * <p>Athena reads the values as the SQL text of an {@code EXECUTE ... USING} list: joined with commas,
     * then read as expressions, one per placeholder in order. So a string arrives quoted ({@code 'eu'}) and
     * a number bare ({@code 10}); {@code 1 + 1} is one expression, so {@code SELECT ? * 2} gives 4; and a
     * line comment in a value runs on over the values after it, so {@code 1 -- x} and {@code 2} count as
     * one. A value that is not one expression is read as a string instead (see {@link #usingListEntry}).
     * Each expression replaces its placeholder in parentheses, with its comments blanked, so it keeps its
     * precedence inside the statement; a lone literal goes in bare, so the statement reads as if it had been
     * written there, a JSON path for {@link #translate} included.
     *
     * <p>A statement without placeholders runs as written, whatever parameters it is given, as on Athena.
     * Otherwise the counts must match. If they don't, with no parameters at all included, Athena fails the
     * query with Trino's error at where the statement starts:
     *
     * <pre>INVALID_PARAMETER_USAGE: line 1:1: Incorrect number of parameters: expected 2 but found 1</pre>
     *
     * A {@code ?} in a literal, a quoted identifier or a comment is not a placeholder.
     *
     * <p>TODO: named prepared statements ({@code PREPARE} / {@code EXECUTE ... USING}) bind the same way
     * but are not supported.
     *
     * @throws AwsException when the counts differ, which fails the query
     */
    static String bindParameters(String statement, List<String> parameters) {
        if (statement == null) {
            return null;
        }
        List<Integer> placeholders = new ArrayList<>();
        int i = 0;
        while (i < statement.length()) {
            int skipped = skipLiteralOrComment(statement, i);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            if (statement.charAt(i) == '?') {
                placeholders.add(i);
            }
            i++;
        }
        if (placeholders.isEmpty()) {
            return statement;
        }
        List<String> values = parameters == null || parameters.isEmpty()
                ? List.of()
                : splitTopLevel(String.join(", ", parameters.stream().map(TrinoSqlCompatibility::usingListEntry)
                        .toList()), true);
        if (values.size() != placeholders.size()) {
            throw new AwsException("InvalidRequestException", "INVALID_PARAMETER_USAGE: " + statementPosition(statement)
                    + ": Incorrect number of parameters: expected " + placeholders.size() + " but found " + values.size(),
                    400);
        }
        StringBuilder bound = new StringBuilder(statement.length());
        int last = 0;
        for (int k = 0; k < placeholders.size(); k++) {
            int at = placeholders.get(k);
            String expression = withoutComments(values.get(k)).strip();
            boolean literal = !expression.isEmpty() && (skipLiteralOrComment(expression, 0) == expression.length()
                    || expression.chars().allMatch(c -> Character.isDigit(c) || c == '.'));
            // Spaced where it would run into the text around it: 1 bound in SELECT ?e2 is not 1e2.
            String before = at > 0 && runsInto(statement.charAt(at - 1)) ? " " : "";
            String after = at + 1 < statement.length() && runsInto(statement.charAt(at + 1)) ? " " : "";
            bound.append(statement, last, at).append(before).append(literal ? expression : "(" + expression + ")")
                    .append(after);
            last = at + 1;
        }
        return bound.append(statement, last, statement.length()).toString();
    }

    /** Whether a bound value next to {@code c} would join the token {@code c} belongs to. */
    private static boolean runsInto(char c) {
        return isIdentifierChar(c) || c == '.' || c == '\'' || c == '"' || c == '`';
    }

    /**
     * {@code value} as Athena (engine v3) puts it in the {@code USING} list: as written when it is one
     * expression, and otherwise as a string of its tokens, whitespace and comments dropped. Athena returns
     * {@code 1); SELECT (2} as the string {@code 1);SELECT(2}, {@code 1; SELECT 2} as {@code 1;SELECT2} and
     * {@code 1, 2} as the one parameter {@code 1,2}, so a value can neither end the statement nor add a
     * parameter. A value is taken for more than one expression when, outside its literals and comments, it
     * holds a semicolon or a comma outside brackets, its brackets don't balance or pair up ({@code (1]},
     * {@code ([)]}), or it leaves a quote open:
     * Athena returns {@code 'a} as the string {@code 'a}, and bound as written it would turn the literals after
     * the placeholder inside out.
     *
     * <p>A lone name is not a value either: Athena returns {@code x} as the string {@code x} and {@code "x"} as
     * {@code "x"}, even where a column has that name. The words that are expressions on their own, such as
     * {@code TRUE}, {@code NULL} and {@code CURRENT_DATE} ({@link #EXPRESSION_KEYWORDS}), stay expressions, as
     * on Athena.
     *
     * <p>TODO: Athena reads any value naming a column as a string ({@code x + 1} as {@code x+1}); only a lone
     * name is here, and a longer expression naming one is bound as written. Nor is a value whose tokens make no
     * expression ({@code 1 +}, {@code 1 2}) told apart, which takes a Trino expression parser: it is bound as
     * written, and the query fails on DuckDB.
     */
    private static String usingListEntry(String value) {
        StringBuilder tokens = new StringBuilder(value.length());
        // The brackets still open, innermost last, so a close must match the latest open of its kind.
        StringBuilder open = new StringBuilder();
        boolean expression = true;
        int i = 0;
        while (i < value.length()) {
            char c = value.charAt(i);
            int skipped = skipLiteralOrComment(value, i);
            if (skipped > i) {
                if (c == '\'' || c == '"' || c == '`') {
                    expression &= closedQuote(value, i);
                    tokens.append(value, i, skipped);
                }
                i = skipped;
                continue;
            }
            if (c == '(' || c == '[') {
                open.append(c);
            } else if (c == ')' || c == ']') {
                boolean pairs = !open.isEmpty() && open.charAt(open.length() - 1) == (c == ')' ? '(' : '[');
                expression &= pairs;
                if (pairs) {
                    open.setLength(open.length() - 1);
                }
            } else if (c == ';' || c == ',' && open.isEmpty()) {
                expression = false;
            }
            if (!Character.isWhitespace(c)) {
                tokens.append(c);
            }
            i++;
        }
        String text = tokens.toString();
        boolean bareName = !text.isEmpty() && !Character.isDigit(text.charAt(0))
                && text.chars().allMatch(ch -> isIdentifierChar((char) ch))
                && !EXPRESSION_KEYWORDS.contains(text.toUpperCase(Locale.ROOT));
        boolean quotedName = !text.isEmpty() && (text.charAt(0) == '"' || text.charAt(0) == '`')
                && skipQuoted(text, 0) == text.length();
        return expression && open.isEmpty() && !bareName && !quotedName ? value : "'" + text.replace("'", "''") + "'";
    }

    /** Whether the literal or quoted name starting at {@code i} is closed; {@link #skipQuoted} runs off an open one. */
    private static boolean closedQuote(String sql, int i) {
        // A character after the text tells a quote closed at the very end from one left open.
        return skipQuoted(sql + " ", i) <= sql.length();
    }

    /**
     * Where {@code statement} starts, as Trino locates an error on it: {@code line L:C}, both counted from 1,
     * at its first token that is not a comment. {@code -- lead\nSELECT ?} is at {@code line 2:1}.
     */
    private static String statementPosition(String statement) {
        int at = Math.max(bounds(statement, false).codeStart(), 0);
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < at; i++) {
            if (statement.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return "line " + line + ":" + (at - lineStart + 1);
    }

    /**
     * Where the statement of a query string lies. {@code start} is its first character that is neither
     * whitespace nor a semicolon, -1 when there is none, and {@code end} is just past its last such token: a
     * trailing comment included, the line break that ends a line comment not. {@code codeStart} is its first
     * token that is not a comment either, -1 when it is all comments. {@code several} is whether such a token
     * follows a semicolon that follows one. With {@code nestedComments}, block comments are read as DuckDB
     * reads them (see {@link #skipLiteralOrComment(String, int, boolean)}).
     */
    private record StatementBounds(int start, int end, int codeStart, boolean several) {
    }

    private static StatementBounds bounds(String sql, boolean nestedComments) {
        int start = -1;
        int end = 0;
        int codeStart = -1;
        boolean semicolonAfterStatement = false;
        boolean several = false;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == ';') {
                semicolonAfterStatement |= start >= 0;
                i++;
                continue;
            }
            several |= semicolonAfterStatement;
            start = start < 0 ? i : start;
            int next = skipLiteralOrComment(sql, i, nestedComments);
            boolean comment = sql.startsWith("--", i) || sql.startsWith("/*", i);
            if (next == i) {
                next = i + 1;
            }
            if (!comment && codeStart < 0) {
                codeStart = i;
            }
            // A line comment runs to its line break, which is whitespace after the statement, not part of it.
            end = next;
            while (comment && end > i && Character.isWhitespace(sql.charAt(end - 1))) {
                end--;
            }
            i = next;
        }
        return new StatementBounds(start, end, codeStart, several);
    }

    private static String translateCast(String inner) {
        int as = lastTopLevel(inner, i -> keywordsEnd(inner, i, AS) > i);
        if (as < 0) {
            return translateSyntax(inner);
        }
        return translateSyntax(inner.substring(0, as)) + inner.substring(as, as + 2) + " "
                + translateType(withoutComments(inner.substring(as + 2)).trim());
    }

    /**
     * {@code sql}, which names a zone type, with each call and cast that Trino answers by a value's own zone as
     * the macro that reads a value of such a type there (see {@link #zonedRead}). Any other statement keeps them
     * as written, since no value of it can have such a type and DuckDB turns a plain {@code CAST(ts AS DATE) = d}
     * into a range of {@code ts} that skips row groups, which it does not do for the {@code floci_date} macro.
     */
    private static String withZonedReads(String sql) {
        return rewriteOutsideLiterals(sql, i -> zonedRead(sql, i));
    }

    /** {@code sql} with each {@code date_diff} as the macro that counts a zoned value's units as Athena does. */
    private static String withZonedDateDiffs(String sql) {
        return rewriteOutsideLiterals(sql, i -> zonedDateDiff(sql, i, TrinoSqlCompatibility::withZonedDateDiffs));
    }

    /** The {@code date_diff} call starting at {@code i} as {@code floci_date_diff}; null for anything else. */
    private static Rewrite zonedDateDiff(String sql, int i, UnaryOperator<String> arguments) {
        int close = callClose(sql, i, DATE_DIFF);
        if (close < 0 || namesRelation(sql, i, close)) {
            return null;
        }
        return new Rewrite("floci_date_diff(" + arguments.apply(argumentsOf(sql, i, DATE_DIFF, close)) + ")", close + 1);
    }

    /**
     * The call starting at {@code i} as the macro that reads a value of a zone's type in that zone, and any
     * other value as the call itself does; null for anything else:
     * <ul>
     *   <li>{@code date(x)} and a cast to {@code DATE} or {@code VARCHAR} (see {@link #zonedCast});</li>
     *   <li>{@code hour(x)} and the other {@link #ZONED_FIELDS}, and {@code extract(hour FROM x)}, as
     *       {@code floci_date_part('hour', x)};</li>
     *   <li>{@code date_trunc(unit, x)} as {@code floci_date_trunc(unit, x)}, whose result has the zone's type
     *       too. No function can name its result's type after an argument's, but a {@code CASE} takes the zone's
     *       type when one of its branches has it, so the macro holds a branch that is never taken and is
     *       {@code x} itself. The zone's midnight may be skipped or repeated by a clock change: the result is
     *       then the first instant of the day, or the midnight with the offset {@code x} has.</li>
     *   <li>the sort key of a window whose frame is a {@code RANGE} of an interval (see {@link #rangeSortKey}).</li>
     * </ul>
     */
    private static Rewrite zonedRead(String sql, int i) {
        if (keywordsEnd(sql, i, ORDER_BY) > i) {
            return rangeSortKey(sql, i);
        }
        for (String function : CAST_FUNCTIONS) {
            int close = callClose(sql, i, function);
            if (close >= 0) {
                String cast = zonedCast(function, argumentsOf(sql, i, function, close));
                return cast == null ? null : new Rewrite(cast, close + 1);
            }
        }
        int close = callClose(sql, i, EXTRACT);
        if (close >= 0) {
            String read = zonedExtract(argumentsOf(sql, i, EXTRACT, close));
            return read == null ? null : new Rewrite(read, close + 1);
        }
        close = callClose(sql, i, DATE_TRUNC);
        if (close >= 0) {
            String arguments = argumentsOf(sql, i, DATE_TRUNC, close);
            // The macro names its unit inside a lambda, where DuckDB refuses a subquery, so such a call stays.
            return namesRelation(sql, i, close) || nextKeywords(splitTopLevel(arguments, true).get(0), 0, SELECT) >= 0
                    ? null : new Rewrite("floci_date_trunc(" + withZonedReads(arguments) + ")", close + 1);
        }
        if (callClose(sql, i, DATE_DIFF) >= 0) {
            return zonedDateDiff(sql, i, TrinoSqlCompatibility::withZonedReads);
        }
        close = callClose(sql, i, DATE);
        if (close >= 0) {
            return namesRelation(sql, i, close) ? null
                    : new Rewrite("floci_date(" + withZonedReads(argumentsOf(sql, i, DATE, close)) + ")", close + 1);
        }
        for (String field : ZONED_FIELDS) {
            close = callClose(sql, i, field);
            if (close >= 0) {
                return namesRelation(sql, i, close) ? null
                        : new Rewrite(datePart(field, argumentsOf(sql, i, field, close)), close + 1);
            }
        }
        for (String function : NEIGHBOUR_FUNCTIONS) {
            close = callClose(sql, i, function);
            if (close >= 0) {
                String inner = argumentsOf(sql, i, function, close);
                String arguments = namesRelation(sql, i, close) ? null : neighbourDefault(inner);
                return arguments == null ? null
                        : new Rewrite(sql.substring(i, close - inner.length()) + arguments + ")", close + 1);
            }
        }
        return null;
    }

    /**
     * What the parentheses of a {@code lag} or {@code lead} call with a default hold, with the default as the
     * {@code floci_default} macro gives it; null for a call without one, and for one whose default is a
     * {@code floci_zoned} call, as it is where the value carries its zone beside its instant too (see
     * {@link #withMixedZonesPaired}). A default that carries one in any other form, such as a
     * {@code floci_zoned_at} call or a {@code CASE} that mixes zones, goes to the macro, which gives it as it is.
     *
     * <p>DuckDB casts the default to the type of the value, and floci-duck has no cast to a zone's type from
     * DuckDB's zoned type or from another zone's. A {@code CASE} takes a zone's type when one of its branches has
     * it, so the macro gives a zoned default as the branch that is taken of a {@code CASE} whose other branch is
     * the value. It picks that by the type of the default alone, and gives any other default as it is: DuckDB
     * casts a number or a text to the value's type where a {@code CASE} would refuse to mix the two.
     *
     * <p>The macro binds the value and the default as one pair, in the list a lambda reads and not in its body,
     * where DuckDB refuses a subquery; the pair's fields keep their types, a zone's included. The value is
     * written a second time without its comments, and the default's stay behind the call, so a line comment
     * that ends either one hides no parenthesis.
     */
    private static String neighbourDefault(String inner) {
        List<String> arguments = splitTopLevel(inner, true).stream().map(TrinoSqlCompatibility::withZonedReads).toList();
        if (arguments.size() != 3 || callClose(arguments.get(2).strip(), 0, FLOCI_ZONED) >= 0) {
            return null;
        }
        String fallback = arguments.get(2).stripLeading();
        int end = valueEnd(fallback);
        return arguments.get(0) + "," + arguments.get(1) + ", floci_default(" + withoutComments(arguments.get(0)).strip()
                + ", " + fallback.substring(0, end) + ")" + fallback.substring(end);
    }

    /** Index just past the last word, literal or other character of {@code text}: only space and comments follow. */
    private static int valueEnd(String text) {
        List<Span> tokens = tokens(text, text.length());
        return tokens.isEmpty() ? 0 : tokens.getLast().end();
    }

    /**
     * {@code sql}, which names a zone type, with the value on the left of each comparison with a subquery's rows
     * ({@code x IN (SELECT ...)}, {@code x NOT IN (...)}, {@code x = ANY (...)}, {@code x > ALL (...)},
     * {@code x <> SOME (...)}) as the {@code floci_instant} macro gives it: a value of a zone's type as DuckDB's
     * zoned type, and any other as it is. DuckDB casts the rows to the type of that value, and floci-duck has no
     * cast to a zone's type from DuckDB's zoned type or from another zone's, while every one of them casts to
     * DuckDB's. Trino compares zoned values by their instants, so nothing is lost.
     *
     * <p>The macro picks by the value's type, which DuckDB does not know for an aggregate or a window function
     * when it chooses an overload, so it binds the value in a lambda first (see {@link #let}).
     *
     * <p>A row is compared field by field, so each of its fields is given so. That takes a row that is written out:
     * a macro cannot take apart a column of a row, an array or a map, whose zoned values keep their type and fail
     * against another zone's.
     *
     * <p>Left as written: a list of values, which DuckDB compares one by one; a {@code NULL}, which has no type for
     * the macro to pick by; and a left side that is more than one value (see {@link #operandBefore}), since any sum
     * or difference of a zoned value that {@link #withZonedIntervals} made no call of has DuckDB's zoned type
     * already.
     */
    private static String withInstantComparisons(String sql) {
        String text = sql;
        int from = 0;
        while (true) {
            int at = nextRowQuantifier(text, from);
            if (at < 0) {
                return text;
            }
            int end = comparedEnd(text, at);
            Span operand = end < 0 ? null : operandBefore(text, end);
            String instant = operand == null || !startsExpression(text, operand.start()) ? null
                    : instantOf(text.substring(operand.start(), operand.end()));
            if (instant == null) {
                from = at + 1;
                continue;
            }
            text = text.substring(0, operand.start()) + instant + text.substring(operand.end());
            from = at + 1 + instant.length() - (operand.end() - operand.start());
        }
    }

    /**
     * Index of the first of the {@link #ROW_QUANTIFIERS} at or after {@code from}, outside literals and comments,
     * that a subquery in parentheses follows; -1 when there is none.
     */
    private static int nextRowQuantifier(String text, int from) {
        int i = 0;
        while (i < text.length()) {
            int skipped = skipLiteralOrComment(text, i);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            if (i >= from) {
                for (List<String> quantifier : ROW_QUANTIFIERS) {
                    int end = keywordsEnd(text, i, quantifier);
                    if (end > i && opensSubquery(text, skipSpaceAndComments(text, end))) {
                        return i;
                    }
                }
            }
            i++;
        }
        return -1;
    }

    /** Whether the parenthesis at {@code open} holds a query, itself in more parentheses or not. */
    private static boolean opensSubquery(String text, int open) {
        int i = open;
        while (i < text.length() && text.charAt(i) == '(') {
            i = skipSpaceAndComments(text, i + 1);
        }
        return i > open && QUERY_KEYWORDS.contains(text.substring(i, identifierEnd(text, i)).toUpperCase(Locale.ROOT));
    }

    /**
     * Index just past the value that the quantifier at {@code at} compares with a subquery's rows: before the
     * {@code NOT} of a {@code NOT IN}, and before the comparison operator that {@code ANY}, {@code SOME} or
     * {@code ALL} follows. -1 when no operator stands there, as in {@code UNION ALL (SELECT ...)}.
     */
    private static int comparedEnd(String text, int at) {
        List<Span> tokens = tokens(text, at);
        if (tokens.isEmpty()) {
            return -1;
        }
        Span last = tokens.getLast();
        if (keywordsEnd(text, at, IN) > at) {
            return "NOT".equals(word(text, last)) ? last.start() : at;
        }
        if ("=<>".indexOf(text.charAt(last.start())) < 0) {
            return -1;
        }
        Span before = tokens.size() > 1 ? tokens.get(tokens.size() - 2) : null;
        boolean twoCharacters = before != null && before.end() == last.start()
                && TWO_CHARACTER_COMPARISONS.contains(text.substring(before.start(), last.end()));
        return twoCharacters ? before.start() : last.start();
    }

    /** Whether an expression starts at {@code start}: at the start of {@code text}, or after what no value ends with. */
    private static boolean startsExpression(String text, int start) {
        List<Span> tokens = tokens(text, start);
        if (tokens.isEmpty()) {
            return true;
        }
        char before = text.charAt(tokens.getLast().start());
        return before == '(' || before == ',' || NO_VALUE_KEYWORDS.contains(word(text, tokens.getLast()));
    }

    /**
     * {@code operand}, which ends with its last character, as the {@code floci_instant} macro gives it, a row
     * field by field; null for a {@code NULL}, which stays as written. A row in more parentheses is one too: DuckDB
     * compares a row a macro gives as one value, in which a {@code NULL} equals another.
     */
    private static String instantOf(String operand) {
        if (NULL.equalsIgnoreCase(withoutEnclosingParentheses(withoutComments(operand)))) {
            return null;
        }
        boolean call = callClose(operand, 0, ROW) == operand.length() - 1;
        int open = call ? skipSpaceAndComments(operand, ROW.length()) : 0;
        if (call || operand.startsWith("(") && matchingParen(operand, 0) == operand.length() - 1
                && !opensSubquery(operand, 0)) {
            List<String> fields = splitTopLevel(operand.substring(open + 1, operand.length() - 1), true);
            if (call || fields.size() > 1) {
                return operand.substring(0, open + 1) + fields.stream().map(String::stripLeading)
                        .map(TrinoSqlCompatibility::fieldInstant).collect(Collectors.joining(", ")) + ")";
            }
            int start = skipSpaceAndComments(operand, 1);
            return operand.substring(0, start) + fieldInstant(operand.substring(start, operand.length() - 1)) + ")";
        }
        return "floci_instant(" + operand + ")";
    }

    /**
     * A row's {@code field} as {@link #instantOf} gives it, with the space and comments that end it left behind
     * the call, so a line comment there hides no parenthesis.
     */
    private static String fieldInstant(String field) {
        int end = valueEnd(field);
        String instant = instantOf(field.substring(0, end));
        return (instant == null ? field.substring(0, end) : instant) + field.substring(end);
    }

    /**
     * The {@code ORDER BY} starting at {@code i}, up to its {@code RANGE}, when it sorts a window whose frame
     * reaches an interval away; null for any other. DuckDB compares such a frame's bounds with the key through a
     * cast that floci-duck's zone types have not, so an interval of nothing is added to the key: that gives a
     * zoned key DuckDB's own zoned type and the same instant, and any other key an interval can be added to the
     * value it had.
     */
    private static Rewrite rangeSortKey(String sql, int i) {
        int start = keywordsEnd(sql, i, ORDER_BY);
        int length = matchingParen("(" + sql.substring(start), 0) - 1;
        if (length < 0) {
            return null;
        }
        String rest = sql.substring(start, start + length);
        int range = lastTopLevel(rest, at -> keywordsEnd(rest, at, RANGE) > at);
        if (range < 0 || !holdsInterval(rest.substring(range))) {
            return null;
        }
        Matcher key = SORT_KEY.matcher(withoutComments(rest.substring(0, range)));
        if (!key.matches() || key.group(1).isBlank()) {
            return null;
        }
        return new Rewrite(sql.substring(i, start) + " (" + withZonedReads(key.group(1).strip())
                + ") + INTERVAL '0' SECOND" + key.group(2), start + range);
    }

    /** Whether {@code bounds} writes an {@code INTERVAL}, in parentheses or not, other than as a function's argument. */
    private static boolean holdsInterval(String bounds) {
        int i = 0;
        while (i < bounds.length()) {
            int skipped = skipLiteralOrComment(bounds, i);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            if (keywordsEnd(bounds, i, INTERVAL) > i) {
                return true;
            }
            if (bounds.charAt(i) == '(') {
                String before = lastWord(withoutComments(bounds.substring(0, i)).stripTrailing());
                if (!before.isEmpty() && !FRAME_KEYWORDS.contains(before)) {
                    i = matchingParen(bounds, i);
                }
            }
            i++;
        }
        return false;
    }

    /** The text between the parentheses of the call of {@code function} that starts at {@code i}. */
    private static String argumentsOf(String sql, int i, String function, int close) {
        return sql.substring(skipSpaceAndComments(sql, i + function.length()) + 1, close);
    }

    /**
     * {@code sql} with {@code dow}, as a field of {@code extract}, as DuckDB's {@code isodow}: Trino numbers the
     * days from Monday, 1, to Sunday, 7, where DuckDB's {@code dow} gives 0 for Sunday.
     */
    private static String withIsoWeekdays(String sql) {
        return rewriteOutsideLiterals(sql, i -> {
            if (callClose(sql, i, EXTRACT) < 0) {
                return null;
            }
            int start = skipSpaceAndComments(sql, skipSpaceAndComments(sql, i + EXTRACT.length()) + 1);
            int end = identifierEnd(sql, start);
            return DOW.equalsIgnoreCase(sql.substring(start, end))
                    ? new Rewrite(sql.substring(i, start) + "isodow", end)
                    : null;
        });
    }

    /** {@code extract(field FROM x)}, given what its parentheses hold, as {@link #datePart}; null for any other form. */
    private static String zonedExtract(String inner) {
        int start = skipSpaceAndComments(inner, 0);
        int end = identifierEnd(inner, start);
        int from = skipSpaceAndComments(inner, end);
        int value = keywordsEnd(inner, from, FROM);
        String field = inner.substring(start, end).toUpperCase(Locale.ROOT);
        return value > from && (ZONED_FIELDS.contains(field) || ZONED_EXTRACT_FIELDS.contains(field))
                ? datePart(field, inner.substring(value))
                : null;
    }

    private static String datePart(String field, String value) {
        return "floci_date_part('" + field.toLowerCase(Locale.ROOT) + "', " + withZonedReads(value).stripLeading() + ")";
    }

    /** A cast to {@code VARCHAR} or {@code DATE} as the macro that reads a zone's type; null for any other cast. */
    private static String zonedCast(String function, String inner) {
        int as = lastTopLevel(inner, i -> keywordsEnd(inner, i, AS) > i);
        if (as >= 0 && VARCHAR_TYPE.matcher(withoutComments(inner.substring(as + 2)).strip()).matches()) {
            return "floci_varchar(" + withZonedReads(inner.substring(0, as)) + ")";
        }
        return dateCast(function, inner);
    }

    /**
     * A {@code CAST} or {@code TRY_CAST} to {@code DATE} as a call of the {@code floci_date} or
     * {@code floci_try_date} macro, which reads a value of a zone's type in that zone; null for a cast to any
     * other type. A cast is planned by the types alone, and floci-duck's zone types have none to {@code DATE}.
     * {@code date(x)} is the same cast to DuckDB's parser, so no macro of that name is ever called and it is
     * rewritten too. A cast to an array of {@code DATE}, at any depth, tells by the type of the whole value
     * whether its elements have a zone's type, and reads each one in that zone if so. Any other value keeps the
     * cast to the array type, since it may be no list at all: a JSON value is cast to one as a whole. The lambda
     * over a list of that one value is there to write the value once.
     */
    private static String dateCast(String function, String inner) {
        int as = lastTopLevel(inner, i -> keywordsEnd(inner, i, AS) > i);
        if (as < 0) {
            return null;
        }
        String type = withoutComments(inner.substring(as + 2)).trim();
        int depth = 0;
        for (String element = arrayElement(type); element != null; element = arrayElement(type)) {
            type = element;
            depth++;
        }
        if (!DATE.equalsIgnoreCase(type)) {
            return null;
        }
        String value = withZonedReads(inner.substring(0, as));
        if (depth == 0) {
            return ("CAST".equals(function) ? "floci_date(" : "floci_try_date(") + value + ")";
        }
        String dimensions = "[]".repeat(depth);
        StringBuilder dates = new StringBuilder();
        String element = "CAST(floci_a AS TIMESTAMP WITH TIME ZONE" + dimensions + ")";
        for (int level = 1; level <= depth; level++) {
            dates.append("list_transform(").append(element).append(", lambda floci_e").append(level).append(": ");
            element = "floci_e" + level;
        }
        dates.append("floci_zone_date(").append(element).append(", typeof(floci_a))").append(")".repeat(depth));
        return "list_transform([" + value + "], lambda floci_a: CASE WHEN floci_is_zone_type(typeof(floci_a)) THEN "
                + dates + " ELSE " + function + "(floci_a AS DATE" + dimensions + ") END)[1]";
    }

    /** The element type of the array type {@code type}, in any of Trino's spellings; null for any other type. */
    private static String arrayElement(String type) {
        Matcher postfix = POSTFIX_ARRAY_TYPE.matcher(type);
        if (postfix.matches()) {
            return postfix.group(1);
        }
        Matcher array = ARRAY_TYPE.matcher(type);
        return array.matches() ? (array.group(1) == null ? array.group(2) : array.group(1)).trim() : null;
    }

    /**
     * Whether the {@code date (...)} that starts at {@code i} and closes at {@code close} names a relation and
     * its columns, not the function and its argument: after a dot or a closing parenthesis, after one of
     * {@link #RELATION_KEYWORDS}, after a table it is the alias of, or before the {@code AS (} of a CTE.
     */
    private static boolean namesRelation(String sql, int i, int close) {
        String before = withoutComments(sql.substring(0, i)).stripTrailing();
        if (before.endsWith(".") || before.endsWith(")") || RELATION_KEYWORDS.contains(lastWord(before))) {
            return true;
        }
        Matcher table = RELATION_BEFORE_ALIAS.matcher(before);
        if (table.find() && !OPERATOR_KEYWORDS.contains(table.group(1).toUpperCase(Locale.ROOT))) {
            return true;
        }
        int after = skipSpaceAndComments(sql, close + 1);
        int body = keywordsEnd(sql, after, AS) > after ? skipSpaceAndComments(sql, keywordsEnd(sql, after, AS)) : -1;
        return body >= 0 && body < sql.length() && sql.charAt(body) == '(';
    }

    /** The word {@code text} ends with, in upper case; empty when it ends with something else. */
    private static String lastWord(String text) {
        int start = text.length();
        while (start > 0 && isIdentifierChar(text.charAt(start - 1))) {
            start--;
        }
        return text.substring(start).toUpperCase(Locale.ROOT);
    }

    private static String translatePathCall(String inner) {
        List<String> arguments = splitTopLevel(inner, true);
        if (arguments.size() != 2) {
            return translateSyntax(inner);
        }
        String path = arguments.get(1);
        String pointer = jsonPointerLiteral(path.trim());
        return translateSyntax(arguments.get(0)) + "," + (pointer == null ? translateSyntax(path) : " " + pointer);
    }

    /**
     * {@code date_parse(string, format)} with a literal MySQL-style format as {@code strptime} with DuckDB's, cut to
     * milliseconds, the precision of Trino's result. DuckDB's {@code strptime} takes only a constant format, so a
     * format that is computed is left as written for DuckDB to reject. Trino reads a format as Joda does: a
     * specifier it does not know is its letter ({@code %z} matches a {@code z}), {@code %w}, {@code %U}, {@code %u},
     * {@code %V}, {@code %X} and {@code %D} fail the call, a two-digit year is one from 1970 to 2069 where DuckDB's
     * is one from 1969 to 2068, and a time without a date is on 1970-01-01 where DuckDB's is on 1900-01-01, which is
     * as far before as Trino's is after. The string is written once, bound by a lambda where it is read twice, so
     * nested calls grow the query linearly.
     */
    private static String translateDateParse(String inner, String call) {
        List<String> arguments = splitTopLevel(inner, true);
        String format = arguments.size() == 2 ? withoutComments(arguments.get(1)).strip() : "";
        if (!isStringLiteral(format)) {
            return call.substring(0, call.indexOf('(') + 1) + translateSyntax(inner) + ")";
        }
        String input = translateSyntax(arguments.get(0));
        String mysqlFormat = format.substring(1, format.length() - 1).replace("''", "'");
        Character refused = firstSpecifier(mysqlFormat, REFUSED_DATE_SPECIFIERS);
        if (refused != null) {
            return "CASE WHEN (" + input + ") IS NULL THEN NULL ELSE CAST(error('INVALID_FUNCTION_ARGUMENT: %"
                    + refused + " not supported in date format string') AS TIMESTAMP) END";
        }
        String parsed = parsedToMillis("strptime", input, duckDbTimeFormat(mysqlFormat, "%f"));
        if (firstSpecifier(mysqlFormat, "f") != null) {
            parsed = "list_transform([" + input + "], lambda floci_s: coalesce("
                    + parsedToMillis("try_strptime", "floci_s", duckDbTimeFormat(mysqlFormat, "%f")) + ", "
                    + parsedToMillis("strptime", "floci_s", duckDbTimeFormat(mysqlFormat, "%n")) + "))[1]";
        }
        if (firstSpecifier(mysqlFormat, "y") != null) {
            return "floci_two_digit_year(" + parsed + ")";
        }
        return firstSpecifier(mysqlFormat, DATE_SPECIFIERS) != null ? parsed : "(" + parsed + " + INTERVAL 70 YEAR)";
    }

    private static String parsedToMillis(String function, String input, String duckFormat) {
        return "date_trunc('millisecond', " + function + "(" + input + ", '" + duckFormat.replace("'", "''") + "'))";
    }

    /**
     * A MySQL-style date format in the specifiers DuckDB's {@code strptime} reads, with {@code %f} as
     * {@code fraction}: DuckDB's {@code %f} reads up to six digits and {@code %n} up to nine, but only into a
     * nanosecond timestamp, which ends in 2262.
     */
    private static String duckDbTimeFormat(String format, String fraction) {
        StringBuilder out = new StringBuilder(format.length() + 8);
        int i = 0;
        while (i < format.length()) {
            char c = format.charAt(i);
            if (c != '%') {
                out.append(c);
                i++;
                continue;
            }
            if (i + 1 < format.length()) {
                char specifier = format.charAt(i + 1);
                out.append(specifier == 'f' ? fraction
                        : MYSQL_TO_DUCKDB_SPECIFIERS.getOrDefault(specifier, String.valueOf(specifier)));
            }
            i += 2;
        }
        return out.toString();
    }

    /** The first specifier in {@code format} among {@code specifiers}, {@code %%} being a literal percent, or null. */
    private static Character firstSpecifier(String format, String specifiers) {
        for (int i = 0; i + 1 < format.length(); i++) {
            if (format.charAt(i) == '%' && specifiers.indexOf(format.charAt(++i)) >= 0) {
                return format.charAt(i);
            }
        }
        return null;
    }

    /** The text replacing a construct, and the index just past the construct it replaces. */
    private record Rewrite(String text, int end) {
    }

    /**
     * The multi-argument {@code UNNEST} source starting at {@code i}, rewritten for DuckDB; null for anything else.
     *
     * <p>Trino zips the arrays of a multi-argument {@code UNNEST} into one row per position, padding the shorter ones
     * with NULL, a NULL array counting as an empty one:
     *
     * <pre>CROSS JOIN UNNEST(names, vals) AS facet (column_name, value)</pre>
     *
     * DuckDB's {@code unnest} takes one argument, but a {@code SELECT} holding several {@code unnest} calls zips them
     * the same way, NULL padding included, so the source becomes a lateral subquery with one call per array:
     *
     * <pre>CROSS JOIN LATERAL (SELECT unnest(names), unnest(vals)) AS facet (column_name, value)</pre>
     *
     * Checked against Athena (engine v3): the shorter array on either side, a NULL array beside another, both empty
     * under {@code CROSS JOIN} (no rows) and under {@code LEFT JOIN ... ON TRUE} (one row of NULLs). The column list
     * names the subquery's columns, as in Trino, rather than aliases inside it: DuckDB would resolve an array that
     * names an outer column called like an earlier alias to that alias. Each array is translated too, so a
     * {@code CAST(... AS ARRAY<JSON>)} in one still becomes DuckDB's, and comments in the arrays or the column list are
     * dropped, so a line comment cannot run on over the text around it.
     *
     * <p>Any {@code UNNEST(} with two or more arguments, an alias and a column list naming one column per array is
     * rewritten; that is only ever a {@code FROM} source. Without a column list, with one that doesn't name every
     * array, or with a clause keyword where an alias given without {@code AS} would be, the source is left as written
     * for DuckDB to reject. A single-argument {@code UNNEST} of an array needs nothing: DuckDB runs it as Athena does,
     * {@code WITH ORDINALITY} included.
     *
     * <p>TODO: left as written are a multi-argument {@code UNNEST ... WITH ORDINALITY}, one without a column list,
     * which Trino names by position, and a {@code MAP} argument, which Athena expands into key and value columns (a
     * single-argument {@code UNNEST} of a {@code MAP} fails on DuckDB too).
     */
    private static Rewrite multiArgumentUnnest(String sql, int i) {
        int close = callClose(sql, i, UNNEST);
        if (close < 0) {
            return null;
        }
        int open = skipSpaceAndComments(sql, i + UNNEST.length());
        List<String> arrays = splitTopLevel(sql.substring(open + 1, close), true);
        if (arrays.size() < 2) {
            return null;
        }
        // The alias, after an optional AS; without AS, a word that ends the source is not one.
        int aliasStart = skipSpaceAndComments(sql, close + 1);
        boolean as = keywordsEnd(sql, aliasStart, AS) > aliasStart;
        if (as) {
            aliasStart = skipSpaceAndComments(sql, aliasStart + 2);
        }
        int aliasEnd = identifierEnd(sql, aliasStart);
        String alias = sql.substring(aliasStart, aliasEnd);
        if (alias.isEmpty() || !as && CLAUSE_KEYWORDS.contains(alias.toUpperCase(Locale.ROOT))) {
            return null;
        }
        int columnsOpen = skipSpaceAndComments(sql, aliasEnd);
        int columnsClose = columnsOpen < sql.length() && sql.charAt(columnsOpen) == '(' ? matchingParen(sql, columnsOpen) : -1;
        if (columnsClose < 0) {
            return null;
        }
        String columnList = withoutComments(sql.substring(columnsOpen + 1, columnsClose));
        List<String> columns = splitTopLevel(columnList, true).stream().map(String::strip).toList();
        if (columns.size() != arrays.size()
                || !columns.stream().allMatch(column -> !column.isEmpty() && identifierEnd(column, 0) == column.length())) {
            return null;
        }
        StringBuilder lateral = new StringBuilder("LATERAL (SELECT ");
        for (int k = 0; k < arrays.size(); k++) {
            lateral.append(k > 0 ? ", " : "").append("unnest(")
                    .append(translateSyntax(withoutComments(arrays.get(k))).strip()).append(')');
        }
        return new Rewrite(lateral.append(") AS ").append(alias).append(" (").append(String.join(", ", columns))
                .append(')').toString(), columnsClose + 1);
    }

    /**
     * {@code sql} with each {@code with_timezone} and {@code from_iso8601_timestamp} call that names its zone in
     * a literal cast to that zone's type (see {@link ZonedTimestampTypes}).
     *
     * <p>Trino's zoned timestamp carries its zone, which every later use of the value reads: {@code to_iso8601},
     * {@code date}, how the result shows it. DuckDB's holds the instant alone, and floci-duck lets a type carry
     * the zone instead, through a CTE, a subquery, an aggregate, a set operation and into the result's columns.
     * No function can give its result a type by an argument's value, so the cast is written here, for a zone the
     * text shows:
     * <ul>
     *   <li>{@code with_timezone(x, 'Asia/Tokyo')}: the zone, a name or an offset;</li>
     *   <li>{@code from_iso8601_timestamp('2026-12-02T17:22:50+09:00')}: the {@code +hh:mm} or {@code -hh:mm}
     *       that ends the literal.</li>
     * </ul>
     * The zone is named as Athena shows it (see {@link #canonicalZone}), in the call as well, since DuckDB does
     * not know every name Athena does. UTC gets no cast, since that is how a value without a zone type is shown,
     * and neither does a zone that is computed: such a value keeps the instant and is shown in UTC. Each zone
     * that gets one is added to {@code zones}.
     */
    private static String withZoneTypes(String sql, Set<String> zones) {
        return rewriteOutsideLiterals(sql, i -> zoneTyped(sql, i, zones));
    }

    /** The call of a {@link #ZONE_PRODUCERS} function starting at {@code i}, cast to the type of the zone it names. */
    private static Rewrite zoneTyped(String sql, int i, Set<String> zones) {
        for (String name : ZONE_PRODUCERS) {
            int close = callClose(sql, i, name);
            if (close < 0) {
                continue;
            }
            int open = skipSpaceAndComments(sql, i + name.length());
            String arguments = sql.substring(open + 1, close);
            String literal = zoneLiteral(name, arguments);
            String zone = literal == null ? null : canonicalZone(literal);
            if (zone != null && !FROM_ISO8601_TIMESTAMP.equals(name)) {
                int at = lastLiteral(arguments);
                arguments = arguments.substring(0, at) + "'" + zone + "'" + arguments.substring(at + literal.length() + 2);
            }
            String call = sql.substring(i, open + 1) + withZoneTypes(arguments, zones) + ")";
            return new Rewrite(zone == null ? call : inZoneType(call, zone, zones), close + 1);
        }
        return null;
    }

    /**
     * {@code sql} with each {@code at_timezone(x, 'zone')} and {@code x AT TIME ZONE 'zone'} as the instant of
     * {@code x} cast to that zone's type, so the zone it moves a value to travels with the result as one written
     * by {@code with_timezone} does (see {@link #withZoneTypes}). Trino reads a timestamp without a zone as an
     * instant in UTC there, and a zoned one as the instant it is, which the {@code floci_at_timezone} macro does.
     * A zone that is computed has no type to name, so such a call stays with the {@code timezone} macro.
     */
    private static String withZonedAtTimeZone(String sql, Set<String> zones) {
        String calls = rewriteOutsideLiterals(sql, i -> atTimezoneCall(sql, i, zones));
        String text = calls;
        int from = 0;
        while (true) {
            int at = nextKeywords(text, from, AT_TIME_ZONE);
            if (at < 0) {
                return text;
            }
            int literal = skipSpaceAndComments(text, keywordsEnd(text, at, AT_TIME_ZONE));
            String zone = namedZone(text, literal);
            Span operand = zone == null ? null : operandBefore(text, at);
            if (operand == null) {
                from = at + 1;
                continue;
            }
            int end = skipQuoted(text, literal);
            List<IntervalTerm> shifts = intervalsAfter(text, operand.start(), end);
            int shifted = shifts.isEmpty() ? end : shifts.getLast().end();
            String moved = movedToZone(text.substring(operand.start(), operand.end()), zone, text, shifts, zones);
            text = text.substring(0, operand.start()) + moved + text.substring(shifted);
            from = operand.start() + moved.length();
        }
    }

    /**
     * {@code sql} with each {@code CASE}, {@link #MERGING_CALLS} call and {@link #ZONE_PASSING_CALLS} call that can
     * give values moved to more than one zone, or to a computed one, carrying the instant and the zone of each value
     * ({@code floci_zoned}) up to its own result, which {@code floci_zoned_time} gives as the {@code timezone}
     * macro does for a computed zone: the wall time of the zone of the value it took. DuckDB gives such an
     * expression one type, which would read every value in one of the zones, where Athena reads each in its own
     * (the per-row {@code CASE z WHEN 'Europe/London' THEN ts AT TIME ZONE 'Europe/London' ... END}). The zones are
     * those of the values it can give, also through another such expression, and not those of a condition or of
     * a move before the last. {@code greatest}, {@code least}, {@code max}, {@code min} and {@code nullif} compare
     * the instants, so the wall time is only taken outside the outermost of these expressions. One that is moved
     * to a zone itself or is compared (see {@link #isCompared}) gives its instant instead
     * ({@code floci_zoned_instant}), and one that a query groups by stays as it is carried, which is what its
     * other uses in the query then start from.
     *
     * <p>A value moved to a computed zone is carried the same way ({@code floci_zoned_at}), on its own too, so that
     * it is compared by its instant with one whose zone is a type. A statement that gives no value such a type,
     * by an {@code AT TIME ZONE} or as {@code typed} says, holds no such value, and is left as it is.
     */
    private static String withMixedZonesPaired(String sql, boolean typed) {
        List<Span> tokens = tokens(sql, sql.length());
        ZonedValues values = new ZonedValues(new HashMap<>(), new HashMap<>());
        List<Span> outermost = new ArrayList<>();
        List<Span> operands = new ArrayList<>();
        List<Span> grouped = new ArrayList<>();
        for (int j = 0; j < tokens.size(); j++) {
            MovedValue moved = movedValue(sql, tokens, j);
            if (moved != null) {
                values.moved().put(moved.value(), moved);
                outermost.add(moved.value());
            }
            MergedValue expression = mergedValue(sql, tokens, j);
            if (expression == null) {
                expression = zonePassingValue(sql, tokens, j);
            }
            if (expression == null) {
                expression = zonedCastValue(sql, tokens, j);
            }
            if (expression != null) {
                values.merged().put(expression.value(), expression);
                outermost.add(expression.value());
            }
            addMoveOperand(sql, tokens, j, operands);
            addGroupedValues(sql, tokens, j, grouped);
        }
        if (!typed && values.moved().values().stream().allMatch(
                moved -> moved.zone() == null || UTC.equals(canonicalZone(moved.zone())))) {
            return sql;
        }
        String named = withCarriedOrdinalsNamed(sql, tokens, values);
        if (!named.equals(sql)) {
            return withMixedZonesPaired(named, typed);
        }
        outermost.sort(Comparator.comparingInt(Span::start).thenComparing(Span::end, Comparator.reverseOrder()));
        Set<Span> paired = new HashSet<>();
        List<Insertion> insertions = new ArrayList<>();
        for (Span value : outermost) {
            if (!paired.contains(value) && values.carriesZones(value)) {
                if (!grouped.contains(value)) {
                    boolean instant = operands.contains(value) || isCompared(sql, tokens, value, values);
                    insertions.add(Insertion.before(value, instant ? "floci_zoned_instant(" : "floci_zoned_time("));
                    insertions.add(Insertion.after(value));
                }
                pair(value, values, paired, insertions);
            }
        }
        insertions.sort(Comparator.comparingInt(Insertion::at).thenComparingInt(Insertion::rank));
        StringBuilder out = new StringBuilder(sql.length());
        int from = 0;
        for (Insertion insertion : insertions) {
            out.append(sql, from, insertion.at()).append(insertion.text());
            from = insertion.end();
        }
        return out.append(sql, from, sql.length()).toString();
    }

    /**
     * {@code sql} with each position in a {@code GROUP BY} ({@code GROUP BY 1}) that stands for a value that carries
     * its zone replaced by that expression, so the query groups by what is carried and not by the wall time it shows.
     */
    private static String withCarriedOrdinalsNamed(String sql, List<Span> tokens, ZonedValues values) {
        StringBuilder out = new StringBuilder(sql.length());
        int from = 0;
        for (int j = 0; j < tokens.size(); j++) {
            List<Span> grouped = new ArrayList<>();
            addGroupedValues(sql, tokens, j, grouped);
            List<Span> selected = null;
            for (Span element : grouped) {
                String position = sql.substring(element.start(), element.end());
                if (!POSITION.matcher(position).matches()) {
                    continue;
                }
                selected = selected == null ? selectedValues(sql, tokens, j, values) : selected;
                int index = Integer.parseInt(position) - 1;
                if (index >= 0 && index < selected.size() && values.carriesZones(selected.get(index))) {
                    Span value = selected.get(index);
                    out.append(sql, from, element.start()).append(sql, value.start(), value.end());
                    from = element.end();
                }
            }
        }
        return out.append(sql, from, sql.length()).toString();
    }

    /**
     * What the query whose {@code GROUP BY} is at the token {@code group} selects, a value that carries its zone
     * without its alias, as {@link #addValue} has it; up to a {@code *}, after which a position names no item that can be told.
     */
    private static List<Span> selectedValues(String sql, List<Span> tokens, int group, ZonedValues zoned) {
        int select = group - 1;
        for (int depth = 0; select >= 0; select--) {
            char c = sql.charAt(tokens.get(select).start());
            if (c == ')' || c == ']') {
                depth++;
            } else if (c == '(' || c == '[') {
                depth--;
            }
            if (depth < 0) {
                return List.of();
            }
            if (depth == 0 && "SELECT".equals(word(sql, tokens.get(select)))) {
                break;
            }
        }
        List<Span> values = new ArrayList<>();
        int first = select + 1;
        if (select >= 0 && Set.of("DISTINCT", "ALL").contains(word(sql, tokens.get(first)))) {
            first++;
        }
        int depth = 0;
        for (int k = first; select >= 0 && k < group; k++) {
            char c = sql.charAt(tokens.get(k).start());
            String word = word(sql, tokens.get(k));
            boolean last = depth == 0 && "FROM".equals(word) && !"DISTINCT".equals(word(sql, tokens.get(k - 1)));
            if (c == '(' || c == '[') {
                depth++;
            } else if (c == ')' || c == ']') {
                depth--;
            } else if (last || depth == 0 && c == ',') {
                if (k == first || sql.charAt(tokens.get(k - 1).start()) == '*') {
                    return values;
                }
                List<Span> item = new ArrayList<>();
                addValue(sql, tokens, first, k, item);
                if (k - first > 1 && isName(sql, tokens.get(k - 1))) {
                    boolean as = "AS".equals(word(sql, tokens.get(k - 2)));
                    addValue(sql, tokens, first, as ? k - 2 : k - 1, item);
                }
                values.add(item.stream().filter(zoned::carriesZones).findFirst().orElse(item.getFirst()));
                first = k + 1;
            }
            if (last) {
                return values;
            }
        }
        return values;
    }

    /** Adds what makes {@code value}, and so each value it can give, a {@code floci_zoned} one. */
    private static void pair(Span value, ZonedValues values, Set<Span> paired, List<Insertion> insertions) {
        MergedValue expression = values.merged().get(value);
        boolean cast = expression != null && CAST_FUNCTIONS.contains(expression.call()) && !values.zones(value).isEmpty();
        if (expression != null && (cast || MERGING.contains(expression.call()) || values.carriesZones(value))) {
            paired.add(value);
            if (cast) {
                Span inner = expression.values().getFirst();
                insertions.add(new Insertion(value.start(), inner.start(), 3, ""));
                insertions.add(new Insertion(inner.end(), value.end(), 1, ""));
            }
            if (PAIRED_CALLS.contains(expression.call())) {
                insertions.add(Insertion.before(value, "floci_zoned_"));
            }
            if (expression.list() != null) {
                insertions.add(new Insertion(expression.list().start(), expression.list().start(), 2, "["));
                insertions.add(new Insertion(expression.list().end(), expression.list().end(), 1, "]"));
            }
            expression.values().forEach(inner -> pair(inner, values, paired, insertions));
            expression.compared().forEach(inner -> pair(inner, values, paired, insertions));
        } else if (values.moved().containsKey(value) && values.moved().get(value).zone() == null) {
            paired.add(value);
            insertions.addAll(values.moved().get(value).carried());
        } else {
            insertions.add(Insertion.before(value, "floci_zoned("));
            insertions.add(Insertion.after(value));
        }
    }

    /**
     * Text to put in at {@code at} for what runs from there to {@code end}, mostly nothing: of several at one
     * place, what closes comes first and then what opens, by rank, the outer before the inner.
     */
    private record Insertion(int at, int end, int rank, String text) {

        private static Insertion before(Span value, String text) {
            return new Insertion(value.start(), value.start(), 3, text);
        }

        private static Insertion after(Span value) {
            return closing(value.end());
        }

        private static Insertion closing(int at) {
            return new Insertion(at, at, 0, ")");
        }
    }

    /** The fewest and the most arguments a function takes, and the indexes of those whose zone its value can have. */
    private record ZonePassing(int fewest, int most, List<Integer> zoned) {
    }

    /**
     * A {@code CASE}, a {@link #MERGING_CALLS} call, a {@link #ZONE_PASSING_CALLS} one or a cast to
     * {@code TIMESTAMP WITH TIME ZONE}, by its name {@code call}: the {@code values} whose zones it can have, those only {@code compared} with them, and the
     * arguments that its {@code floci_zoned} counterpart takes as a {@code list}, or null.
     */
    private record MergedValue(String call, Span value, List<Span> values, List<Span> compared, Span list) {
    }

    /** The values of a statement that can have a zone by their place in it: those {@code moved} and {@code merged}. */
    private record ZonedValues(Map<Span, MovedValue> moved, Map<Span, MergedValue> merged) {

        /** What {@link #zones} has for a computed zone, which is the name of none. */
        private static final String COMPUTED = "";

        /** Whether {@code value} can have more than one zone or a computed one, which no type can name. */
        private boolean carriesZones(Span value) {
            Set<String> zones = zones(value);
            return zones.size() > 1 || zones.contains(COMPUTED);
        }

        /** Whether a value moved to a zone, or that can be one, starts at {@code at}. */
        private boolean startAt(int at) {
            return moved.keySet().stream().anyMatch(value -> value.start() == at)
                    || merged.keySet().stream().anyMatch(value -> value.start() == at && !zones(value).isEmpty());
        }

        /** The zones {@code value} can be moved to last. */
        private Set<String> zones(Span value) {
            if (moved.containsKey(value)) {
                String zone = moved.get(value).zone();
                return Set.of(zone == null ? COMPUTED : canonicalZone(zone));
            }
            Set<String> zones = new HashSet<>();
            if (merged.containsKey(value)) {
                merged.get(value).values().forEach(inner -> zones.addAll(zones(inner)));
            }
            return zones;
        }
    }

    /**
     * The zone that the literal at {@code literal} names, as it is written, or null when there is no literal, when
     * it can name no zone and when it is only the start of a concatenation.
     */
    private static String namedZone(String sql, int literal) {
        if (literal >= sql.length() || sql.charAt(literal) != '\'' || !closedQuote(sql, literal)) {
            return null;
        }
        int end = skipQuoted(sql, literal);
        String zone = sql.substring(literal + 1, end - 1);
        return ZONE_NAME.matcher(zone).matches() && !sql.startsWith("||", skipSpaceAndComments(sql, end)) ? zone : null;
    }

    /**
     * A value an {@code AT TIME ZONE} or an {@code at_timezone} call moves, with the zone its literal names, or null
     * for a zone that is computed, and then with what turns it into a {@code floci_zoned_at} that gives it as it
     * is {@code carried}.
     */
    private record MovedValue(Span value, String zone, List<Insertion> carried) {
    }

    /**
     * The value that the {@code AT TIME ZONE} or the {@code at_timezone} call at the token {@code j} gives, with
     * the interval literals added to it, when that zone is a literal as {@link #withZonedAtTimeZone} reads one or
     * is computed by one value; null otherwise.
     */
    private static MovedValue movedValue(String sql, List<Span> tokens, int j) {
        Span first = tokens.get(j);
        Span operand = null;
        Span value = null;
        Span zone = null;
        if (j + 3 < tokens.size() && "AT".equals(word(sql, first)) && endsAtTimeZone(sql, tokens, j + 2)) {
            operand = movedOperand(sql, tokens, j);
            int last = valueEnd(sql, tokens, j + 3);
            if (operand != null && last >= 0) {
                zone = new Span(tokens.get(j + 3).start(), tokens.get(last).end());
                value = new Span(operand.start(), zone.end());
            }
        } else if (AT_TIMEZONE.equals(word(sql, first))) {
            int close = callClose(sql, first.start(), AT_TIMEZONE);
            List<Span> arguments = close < 0 ? List.of() : argumentValues(sql, tokens, j, close);
            if (arguments.size() == 2) {
                zone = arguments.get(1);
                value = new Span(first.start(), close + 1);
            }
        }
        if (value == null) {
            return null;
        }
        List<IntervalTerm> shifts = intervalsAfter(sql, value.start(), value.end());
        Span sum = shifts.isEmpty() ? value : new Span(value.start(), shifts.getLast().end());
        if (sql.charAt(zone.start()) == '\'' && skipQuoted(sql, zone.start()) == zone.end()) {
            String name = namedZone(sql, zone.start());
            return name == null ? null : new MovedValue(sum, name, List.of());
        }
        List<Insertion> carried = new ArrayList<>();
        for (IntervalTerm shift : shifts) {
            carried.add(Insertion.before(value, "floci_zoned_add("));
            carried.add(new Insertion(shift.start(), shift.amount(), 1, ", " + shift.prefix(sql)));
            carried.add(Insertion.closing(shift.end()));
        }
        if (operand == null) {
            carried.add(new Insertion(first.start(), first.end(), 3, "floci_zoned_at"));
        } else {
            carried.add(Insertion.before(value, "floci_zoned_at("));
            carried.add(new Insertion(operand.end(), zone.start(), 1, ", "));
            carried.add(Insertion.after(value));
        }
        return new MovedValue(sum, null, carried);
    }

    /**
     * What the {@code AT TIME ZONE} at the token {@code at} moves: the {@link #operandBefore} it, or the whole of
     * the {@code AT TIME ZONE} that ends there, since the operators apply from left to right.
     */
    private static Span movedOperand(String sql, List<Span> tokens, int at) {
        Span operand = operandBefore(sql, tokens.get(at).start());
        if (operand != null) {
            return operand;
        }
        for (int j = at - 4; j > 0; j--) {
            if ("AT".equals(word(sql, tokens.get(j))) && endsAtTimeZone(sql, tokens, j + 2)
                    && valueEnd(sql, tokens, j + 3) == at - 1) {
                Span moved = movedOperand(sql, tokens, j);
                return moved == null ? null : new Span(moved.start(), tokens.get(at - 1).end());
            }
        }
        return null;
    }

    /**
     * Index of the token that ends the value starting at the token {@code first}, as {@link #valueStart} has the
     * other end: a string literal, an expression in parentheses, a {@code CASE}, a name or a call, or an element
     * or a field of one of them; -1 when none starts there.
     */
    private static int valueEnd(String sql, List<Span> tokens, int first) {
        char c = sql.charAt(tokens.get(first).start());
        String word = word(sql, tokens.get(first));
        int last = first;
        if (c == '\'') {
            return first;
        }
        if (c == '(') {
            last = closing(sql, tokens, first);
        } else if ("CASE".equals(word)) {
            last = caseClosing(sql, tokens, first);
        } else if (!isName(sql, tokens.get(first)) || NO_VALUE_KEYWORDS.contains(word)) {
            return -1;
        }
        while (last >= 0 && last + 1 < tokens.size()) {
            char next = sql.charAt(tokens.get(last + 1).start());
            if (next == '.' && last + 2 < tokens.size() && isName(sql, tokens.get(last + 2))) {
                last += 2;
            } else if (next == '[' || next == '(' && isName(sql, tokens.get(last))) {
                last = closing(sql, tokens, last + 1);
            } else {
                return last;
            }
        }
        return last;
    }

    /** Index of the token that closes the bracket the token {@code open} opens, or -1. */
    private static int closing(String sql, List<Span> tokens, int open) {
        int depth = 0;
        for (int k = open; k < tokens.size(); k++) {
            char c = sql.charAt(tokens.get(k).start());
            if (c == '(' || c == '[') {
                depth++;
            } else if ((c == ')' || c == ']') && --depth == 0) {
                return k;
            }
        }
        return -1;
    }

    /** Index of the {@code END} that closes the {@code CASE} at the token {@code start}, or -1. */
    private static int caseClosing(String sql, List<Span> tokens, int start) {
        int depth = 0;
        for (int k = start; k < tokens.size(); k++) {
            String word = word(sql, tokens.get(k));
            if ("CASE".equals(word)) {
                depth++;
            } else if ("END".equals(word) && --depth == 0) {
                return k;
            }
        }
        return -1;
    }

    /**
     * The {@code CASE} or the {@link #MERGING_CALLS} call that starts at the token {@code j}, or null. The values
     * it can give, each without the parentheses around all of it, are what follows each {@code THEN} and the
     * {@code ELSE} of a {@code CASE}, and each argument of a call but the condition of {@code IF}.
     */
    private static MergedValue mergedValue(String sql, List<Span> tokens, int j) {
        String word = word(sql, tokens.get(j));
        int start = tokens.get(j).start();
        if ("CASE".equals(word)) {
            List<Span> values = new ArrayList<>();
            int depth = 0;
            int value = -1;
            for (int k = j; k < tokens.size(); k++) {
                String next = word(sql, tokens.get(k));
                if ("CASE".equals(next)) {
                    depth++;
                } else if (depth == 1 && ("WHEN".equals(next) || "ELSE".equals(next) || "END".equals(next))) {
                    addValue(sql, tokens, value, k, values);
                    value = "ELSE".equals(next) ? k + 1 : -1;
                    if ("END".equals(next)) {
                        return new MergedValue(word, new Span(start, tokens.get(k).end()), values, List.of(), null);
                    }
                } else if (depth == 1 && "THEN".equals(next)) {
                    value = k + 1;
                } else if ("END".equals(next)) {
                    depth--;
                }
            }
            return null;
        }
        int close = MERGING_CALLS.contains(word) ? callClose(sql, start, word) : -1;
        if (close < 0) {
            return null;
        }
        List<Span> arguments = argumentValues(sql, tokens, j, close);
        List<Span> values = "IF".equals(word) && !arguments.isEmpty() ? arguments.subList(1, arguments.size()) : arguments;
        Span list = COMPARING_CALLS.contains(word) ? new Span(tokens.get(j + 1).end(), close) : null;
        return new MergedValue(word, new Span(start, close + 1), values, List.of(), list);
    }

    /**
     * The {@link #ZONE_PASSING_CALLS} call that starts at the token {@code j}, with its {@code FILTER} and
     * {@code OVER}, or null. A {@code date_trunc} whose unit is a subquery is none, as for {@link #withZonedReads}.
     */
    private static MergedValue zonePassingValue(String sql, List<Span> tokens, int j) {
        String word = word(sql, tokens.get(j));
        ZonePassing call = ZONE_PASSING_CALLS.get(word);
        int close = call == null ? -1 : callClose(sql, tokens.get(j).start(), word);
        if (close < 0) {
            return null;
        }
        List<Span> arguments = argumentValues(sql, tokens, j, close);
        if (arguments.size() < call.fewest() || arguments.size() > call.most()) {
            return null;
        }
        if (DATE_TRUNC.equals(word)
                && nextKeywords(sql.substring(arguments.get(0).start(), arguments.get(0).end()), 0, SELECT) >= 0) {
            return null;
        }
        int end = close + 1;
        for (int k = j; k + 1 < tokens.size(); k++) {
            if (tokens.get(k).start() >= end) {
                String next = word(sql, tokens.get(k));
                if (!CALL_SUFFIXES.contains(next)) {
                    break;
                }
                Span window = tokens.get(k + 1);
                end = sql.charAt(window.start()) == '(' ? matchingParen(sql, window.start()) + 1 : window.end();
                if (end <= window.start()) {
                    return null;
                }
            }
        }
        List<Span> values = call.zoned().stream().filter(index -> index < arguments.size()).map(arguments::get).toList();
        return new MergedValue(word, new Span(tokens.get(j).start(), end), values,
                NULLIF.equals(word) ? List.of(arguments.get(1)) : List.of(), null);
    }

    /**
     * The cast to {@code TIMESTAMP WITH TIME ZONE} that starts at the token {@code j}, or null. It leaves a value
     * moved to a zone as it is, so that is carried without it, while one of any other value, a text too, stays.
     */
    private static MergedValue zonedCastValue(String sql, List<Span> tokens, int j) {
        String word = word(sql, tokens.get(j));
        int start = tokens.get(j).start();
        int close = CAST_FUNCTIONS.contains(word) ? callClose(sql, start, word) : -1;
        if (close < 0) {
            return null;
        }
        int as = -1;
        int depth = 0;
        for (int k = j + 2; k < tokens.size() && tokens.get(k).start() < close; k++) {
            char c = sql.charAt(tokens.get(k).start());
            if (c == '(' || c == '[') {
                depth++;
            } else if (c == ')' || c == ']') {
                depth--;
            } else if (depth == 0 && "AS".equals(word(sql, tokens.get(k)))) {
                as = k;
            }
        }
        if (as < 0) {
            return null;
        }
        Matcher type = MULTI_WORD_TYPE.matcher(withoutComments(sql.substring(tokens.get(as).end(), close)).strip());
        if (!type.matches() || !"TIMESTAMP".equalsIgnoreCase(type.group(1)) || type.group(3) != null) {
            return null;
        }
        List<Span> values = new ArrayList<>();
        addValue(sql, tokens, j + 2, as, values);
        return values.isEmpty() ? null : new MergedValue(word, new Span(start, close + 1), values, List.of(), null);
    }

    /**
     * Adds to {@code operands} what the {@code AT TIME ZONE} or the {@code at_timezone} call at the token
     * {@code j} moves, to a zone that is a literal or computed, as {@link #addValue} has it.
     */
    private static void addMoveOperand(String sql, List<Span> tokens, int j, List<Span> operands) {
        int start = tokens.get(j).start();
        if (AT_TIMEZONE.equals(word(sql, tokens.get(j)))) {
            int close = callClose(sql, start, AT_TIMEZONE);
            List<Span> arguments = close < 0 ? List.of() : argumentValues(sql, tokens, j, close);
            if (arguments.size() == 2) {
                operands.add(arguments.get(0));
            }
        } else if (keywordsEnd(sql, start, AT_TIME_ZONE) > start) {
            Span operand = movedOperand(sql, tokens, j);
            int first = j;
            while (operand != null && first > 0 && tokens.get(first - 1).start() >= operand.start()) {
                first--;
            }
            if (first < j) {
                addValue(sql, tokens, first, j, operands);
            }
        }
    }

    /** Adds to {@code grouped} each expression of the {@code GROUP BY} at the token {@code j}, if one is there. */
    private static void addGroupedValues(String sql, List<Span> tokens, int j, List<Span> grouped) {
        if (!"GROUP".equals(word(sql, tokens.get(j))) || j + 1 >= tokens.size()
                || !"BY".equals(word(sql, tokens.get(j + 1)))) {
            return;
        }
        int depth = 0;
        int value = j + 2;
        for (int k = value; k <= tokens.size(); k++) {
            char c = k < tokens.size() ? sql.charAt(tokens.get(k).start()) : ';';
            if (c == '(' || c == '[') {
                depth++;
            } else if ((c == ')' || c == ']') && depth > 0) {
                depth--;
            } else if (depth == 0) {
                boolean last = c == ')' || c == ';' || GROUP_BY_END.contains(word(sql, tokens.get(k)));
                if (last || c == ',') {
                    addValue(sql, tokens, value, k, grouped);
                    value = k + 1;
                }
                if (last) {
                    return;
                }
            }
        }
    }

    /**
     * Whether {@code value}, also in parentheses or with intervals added to it, is what a comparison, a
     * {@code BETWEEN}, an {@code IN}, a {@code CASE x WHEN y}, a {@code NULLIF}, a {@code date_diff} or a
     * difference of two values compares, which is by instant. What is taken from a value can be an interval, so
     * such a difference is one seen when the other is written as a timestamp or a value of {@code values}. A timestamp is no condition, so one after {@code AND} ends a {@code BETWEEN} and one
     * after {@code WHEN} is compared with the {@code CASE} operand.
     */
    private static boolean isCompared(String sql, List<Span> tokens, Span value, ZonedValues values) {
        int before = tokens.size() - 1;
        while (before >= 0 && tokens.get(before).start() >= value.start()) {
            before--;
        }
        int end = intervalsEnd(sql, value.start(), value.end());
        while (true) {
            int after = before + 1;
            while (after < tokens.size() && tokens.get(after).start() < end) {
                after++;
            }
            char previous = before < 0 ? ' ' : sql.charAt(tokens.get(before).start());
            char next = after == tokens.size() ? ' ' : sql.charAt(tokens.get(after).start());
            String wordBefore = before < 0 ? "" : word(sql, tokens.get(before));
            String wordAfter = after == tokens.size() ? "" : word(sql, tokens.get(after));
            // The > of a lambda's -> and of a named argument's => compares nothing.
            boolean arrow = previous == '>' && before > 0 && "-=".indexOf(sql.charAt(tokens.get(before).start() - 1)) >= 0;
            int other = after + 1;
            while (other < tokens.size() && sql.charAt(tokens.get(other).start()) == '(') {
                other++;
            }
            boolean difference = previous == '-' || next == '-' && other < tokens.size()
                    && ("TIMESTAMP".equals(word(sql, tokens.get(other))) || values.startAt(tokens.get(other).start()));
            if (difference || "=<>!".indexOf(next) >= 0 || "=<>".indexOf(previous) >= 0 && !arrow
                    || COMPARED_BEFORE.contains(wordAfter) || COMPARED_AFTER.contains(wordBefore)
                    || "CASE".equals(wordBefore) && "WHEN".equals(wordAfter)
                    || "FROM".equals(wordBefore) && before > 0 && "DISTINCT".equals(word(sql, tokens.get(before - 1)))) {
                return true;
            }
            if (previous != '(' && previous != ',' || next != ')' && next != ',') {
                return false;
            }
            int open = before;
            for (int depth = 0; open >= 0; open--) {
                char c = sql.charAt(tokens.get(open).start());
                if (c == ')' || c == ']') {
                    depth++;
                } else if ((c == '(' || c == '[') && depth-- == 0) {
                    break;
                }
            }
            String call = open < 1 ? "" : word(sql, tokens.get(open - 1));
            if ("IN".equals(call) || NULLIF.equals(call) || DATE_DIFF.equals(call)) {
                return true;
            }
            if (previous != '(' || next != ')' || open >= 1 && isName(sql, tokens.get(open - 1))
                    && !BEFORE_PARENTHESES.contains(call)) {
                return false;
            }
            end = intervalsEnd(sql, tokens.get(before).start(), tokens.get(after).end());
            before--;
        }
    }

    /** The arguments of the call at the token {@code j} that {@code close} closes, as {@link #addValue} has them. */
    private static List<Span> argumentValues(String sql, List<Span> tokens, int j, int close) {
        List<Span> values = new ArrayList<>();
        int depth = 0;
        int argument = j + 2;
        for (int k = j + 2; k < tokens.size() && tokens.get(k).start() <= close; k++) {
            char c = sql.charAt(tokens.get(k).start());
            if (c == '(' || c == '[') {
                depth++;
            } else if ((c == ')' || c == ']') && depth > 0) {
                depth--;
            } else if (depth == 0 && (c == ',' || c == ')')) {
                addValue(sql, tokens, argument, k, values);
                argument = k + 1;
            }
        }
        return values;
    }

    /**
     * Adds to {@code values} the one in the tokens from {@code first} to before {@code end}, if any, without the
     * parentheses around all of it, which a subquery keeps.
     */
    private static void addValue(String sql, List<Span> tokens, int first, int end, List<Span> values) {
        int a = first;
        int b = end;
        while (a >= 0 && b - a >= 2 && sql.charAt(tokens.get(a).start()) == '('
                && !QUERY_KEYWORDS.contains(word(sql, tokens.get(a + 1)))
                && matchingParen(sql, tokens.get(a).start()) == tokens.get(b - 1).start()) {
            a++;
            b--;
        }
        if (a >= 0 && a < b) {
            values.add(new Span(tokens.get(a).start(), tokens.get(b - 1).end()));
        }
    }

    /** The {@code at_timezone} call starting at {@code i} that names its zone in a literal, as {@link #movedToZone}. */
    private static Rewrite atTimezoneCall(String sql, int i, Set<String> zones) {
        int close = callClose(sql, i, AT_TIMEZONE);
        if (close < 0) {
            return null;
        }
        List<String> arguments = splitTopLevel(argumentsOf(sql, i, AT_TIMEZONE, close), true);
        String zone = arguments.size() == 2 ? withoutComments(arguments.get(1)).strip() : "";
        String name = isStringLiteral(zone) ? namedZone(zone, 0) : null;
        if (name == null) {
            return null;
        }
        List<IntervalTerm> shifts = intervalsAfter(sql, i, close + 1);
        return new Rewrite(movedToZone(withZonedAtTimeZone(arguments.get(0), zones), name, sql, shifts, zones),
                shifts.isEmpty() ? close + 1 : shifts.getLast().end());
    }

    /**
     * The instant of {@code value}, moved by the {@code shifts} read from {@code sql}, cast to the type of
     * {@code zone}, which is added to {@code zones}; UTC has no type, since a zoned timestamp without one is
     * shown in UTC. DuckDB adds an interval to a zone's type as to its own zoned type, which the sum then has, so
     * the cast is around the sum. An interval of days or shorter is added to the instant as written. One of
     * months or years is added by {@code floci_zone_add}, on the zone's wall time, to all that precedes it.
     */
    private static String movedToZone(String value, String zone, String sql, List<IntervalTerm> shifts,
                                      Set<String> zones) {
        String name = canonicalZone(zone);
        String instant = "floci_at_timezone(" + value + ", '" + name + "')";
        for (IntervalTerm shift : shifts) {
            String amount = withZonedAtTimeZone(sql.substring(shift.amount(), shift.end()), zones);
            instant = shift.calendar()
                    ? "floci_zone_add(" + instant + ", '" + name + "', " + shift.prefix(sql) + amount + ")"
                    : instant + sql.substring(shift.start(), shift.amount()) + amount;
        }
        return inZoneType(instant, name, zones);
    }

    /** {@code instant} cast to the type of {@code zone}, which is added to {@code zones}; as it is for UTC. */
    private static String inZoneType(String instant, String zone, Set<String> zones) {
        zones.add(zone);
        return UTC.equals(zone) ? instant : "CAST(" + instant + " AS " + ZonedTimestampTypes.aliasFor(zone) + ")";
    }

    /**
     * An interval added to or taken from a value: the text from {@code start}, where the value or the term before
     * it ends, to {@code end}, with the index of its {@code sign} and of the {@link #intervalProduct} after that,
     * and whether the product is a length on a calendar.
     */
    private record IntervalTerm(int start, int sign, int amount, int end, boolean calendar) {

        /** What to write before the amount to add it; a space keeps two minus signs from starting a comment. */
        private String prefix(String sql) {
            return sql.charAt(sign) != '-' ? "" : sql.charAt(amount) == '-' ? "- " : "-";
        }
    }

    /** An interval literal, alone or multiplied, to the token {@code last}; {@code calendar} as its unit is one. */
    private record IntervalProduct(int last, boolean calendar) {
    }

    /**
     * The intervals added to or taken from the value that runs from {@code start} to {@code end}
     * ({@code + INTERVAL '1' DAY - k * INTERVAL '1' MONTH}), so they can move it before its zone's type is named;
     * none when the value or the last interval is an operand of another operator, which the sum would then no
     * longer be. Each is an {@link #intervalProduct}, whose literal tells a length of time from months.
     */
    private static List<IntervalTerm> intervalsAfter(String sql, int start, int end) {
        List<Span> tokens = tokens(sql, sql.length());
        int next = 0;
        while (next < tokens.size() && tokens.get(next).start() < start) {
            next++;
        }
        if (next > 0 && "+-*/%|".indexOf(sql.charAt(tokens.get(next - 1).end() - 1)) >= 0) {
            return List.of();
        }
        while (next < tokens.size() && tokens.get(next).start() < end) {
            next++;
        }
        List<IntervalTerm> terms = new ArrayList<>();
        int last = end;
        while (next < tokens.size() && isSign(sql, tokens.get(next))) {
            IntervalProduct product = intervalProduct(sql, tokens, next + 1);
            if (product == null) {
                break;
            }
            int termEnd = tokens.get(product.last()).end();
            terms.add(new IntervalTerm(last, tokens.get(next).start(), tokens.get(next + 1).start(), termEnd,
                    product.calendar()));
            last = termEnd;
            next = product.last() + 1;
        }
        return next < tokens.size() && "*/%|".indexOf(sql.charAt(tokens.get(next).start())) >= 0 ? List.of() : terms;
    }

    private static boolean isSign(String sql, Span token) {
        return "+-".indexOf(sql.charAt(token.start())) >= 0;
    }

    /**
     * The interval that starts at the token {@code first}: one literal, also in parentheses, which numbers can
     * multiply or divide ({@code k * INTERVAL '1' DAY}, {@code INTERVAL '1' DAY * 2}). Null when no literal is in
     * the product, as in one of an interval column, whose unit is not seen.
     */
    private static IntervalProduct intervalProduct(String sql, List<Span> tokens, int first) {
        IntervalProduct interval = null;
        int j = first;
        while (true) {
            while (j < tokens.size() && isSign(sql, tokens.get(j))) {
                j++;
            }
            if (j >= tokens.size()) {
                return null;
            }
            IntervalProduct factor = intervalFactor(sql, tokens, j);
            int last = factor != null ? factor.last() : numberEnd(sql, tokens, j);
            if (last < 0) {
                return null;
            }
            interval = factor != null ? factor : interval;
            if (last + 1 == tokens.size() || "*/".indexOf(sql.charAt(tokens.get(last + 1).start())) < 0) {
                return interval == null ? null : new IntervalProduct(last, interval.calendar());
            }
            j = last + 2;
        }
    }

    /**
     * The interval literal at the token {@code j}, or the {@link #intervalProduct} in the parentheses that open there.
     * Null for anything else, also for {@code YEAR TO MONTH}, which DuckDB does not parse.
     */
    private static IntervalProduct intervalFactor(String sql, List<Span> tokens, int j) {
        if (sql.charAt(tokens.get(j).start()) == '(') {
            int close = closing(sql, tokens, j);
            IntervalProduct inner = close < 0 ? null : intervalProduct(sql, tokens, j + 1);
            return inner == null || inner.last() != close - 1 ? null : new IntervalProduct(close, inner.calendar());
        }
        if (j + 2 >= tokens.size() || !INTERVAL.contains(word(sql, tokens.get(j)))
                || sql.charAt(tokens.get(j + 1).start()) != '\'' || !closedQuote(sql, tokens.get(j + 1).start())) {
            return null;
        }
        String unit = word(sql, tokens.get(j + 2));
        boolean range = j + 3 < tokens.size() && TO.contains(word(sql, tokens.get(j + 3)));
        if (CALENDAR_INTERVAL_UNITS.contains(unit)) {
            return range ? null : new IntervalProduct(j + 2, true);
        }
        if (!ELAPSED_INTERVAL_UNITS.contains(unit)
                || range && (j + 4 >= tokens.size() || !ELAPSED_INTERVAL_UNITS.contains(word(sql, tokens.get(j + 4))))) {
            return null;
        }
        return new IntervalProduct(range ? j + 4 : j + 2, false);
    }

    /** Index of the last token of the number or other value at the token {@code j}, with its window if any, or -1. */
    private static int numberEnd(String sql, List<Span> tokens, int j) {
        Matcher number = NUMBER.matcher(sql).region(tokens.get(j).start(), sql.length());
        if (number.lookingAt()) {
            int end = j;
            while (end + 1 < tokens.size() && tokens.get(end + 1).start() < number.end()) {
                end++;
            }
            return end;
        }
        int last = valueEnd(sql, tokens, j);
        while (last >= 0 && last + 2 < tokens.size() && CALL_SUFFIXES.contains(word(sql, tokens.get(last + 1)))) {
            last = sql.charAt(tokens.get(last + 2).start()) == '(' ? closing(sql, tokens, last + 2) : last + 2;
        }
        return last;
    }

    /**
     * {@code sql} with each {@link #intervalProduct} added to or taken from a value that can be of a zone's type as a
     * call of the macro that gives the sum that type too, as Trino keeps the zone: DuckDB's own operator gives its
     * zoned type, which is read and shown in UTC. {@code floci_plus} adds a length of time, {@code floci_plus_months}
     * one of months or years on the zone's calendar; both are DuckDB's operator for any other value. What
     * {@link #withZonedAtTimeZone} and {@link #withMixedZonesPaired} wrote has its intervals in it already.
     */
    private static String withZonedIntervals(String sql) {
        String text = sql;
        List<Span> tokens = tokens(text, text.length());
        int j = 0;
        while (j < tokens.size()) {
            boolean shift = isSign(text, tokens.get(j)) && intervalProduct(text, tokens, j + 1) != null;
            Span operand = shift ? operandBefore(text, tokens.get(j).start()) : null;
            j++;
            if (operand == null || isNeverOfAZoneType(text.substring(operand.start(), operand.end()))) {
                continue;
            }
            List<IntervalTerm> terms = intervalsAfter(text, operand.start(), operand.end());
            if (terms.isEmpty()) {
                continue;
            }
            String sum = text.substring(operand.start(), operand.end());
            for (IntervalTerm term : terms) {
                sum = (term.calendar() ? "floci_plus_months(" : "floci_plus(") + sum + ", " + term.prefix(text)
                        + withZonedIntervals(text.substring(term.amount(), term.end())) + ")";
            }
            text = text.substring(0, operand.start()) + sum + text.substring(terms.getLast().end());
            int end = operand.start() + sum.length();
            tokens = tokens(text, text.length());
            j = 0;
            while (j < tokens.size() && tokens.get(j).start() < end) {
                j++;
            }
        }
        return text;
    }

    /** Whether {@code operand} is a literal, the current time, or what an earlier rewrite added its intervals to. */
    private static boolean isNeverOfAZoneType(String operand) {
        String upper = operand.toUpperCase(Locale.ROOT);
        return operand.endsWith("'") || upper.startsWith("FLOCI_") || EXPRESSION_KEYWORDS.contains(upper)
                || callClose(operand, 0, "NOW") == operand.length() - 1;
    }

    /** Index just past the {@link #intervalsAfter} the value, or {@code end} when there are none. */
    private static int intervalsEnd(String sql, int start, int end) {
        List<IntervalTerm> terms = intervalsAfter(sql, start, end);
        return terms.isEmpty() ? end : terms.getLast().end();
    }

    /** Index of the first {@code keywords} at or after {@code from}, outside literals and comments, or -1. */
    private static int nextKeywords(String text, int from, List<String> keywords) {
        int i = 0;
        while (i < text.length()) {
            int skipped = skipLiteralOrComment(text, i);
            if (skipped > i) {
                i = skipped;
            } else if (i >= from && keywordsEnd(text, i, keywords) > i) {
                return i;
            } else {
                i++;
            }
        }
        return -1;
    }

    /**
     * The operand of the {@code AT TIME ZONE} at {@code at}: the one value before it, since the operator binds
     * tighter than any other. That is a name, qualified or not, a call, with its {@code FILTER} and {@code OVER}
     * if any, a typed literal ({@code TIMESTAMP '...'}), an expression in parentheses, a {@code CASE}, or an
     * element or a field of one of them ({@code x[1]}, {@code f(x).y}). Null for anything else, and for the zone
     * of another {@code AT TIME ZONE}, whose operand would be the whole of that one: its zone is computed, so
     * what it gives is no instant to move (see the {@code timezone} macro).
     */
    private static Span operandBefore(String sql, int at) {
        List<Span> tokens = tokens(sql, at);
        int start = valueStart(sql, tokens, tokens.size() - 1);
        while (start > 1 && CALL_SUFFIXES.contains(word(sql, tokens.get(start - 1)))) {
            start = sql.charAt(tokens.get(start - 2).start()) == ')' ? valueStart(sql, tokens, start - 2) : -1;
        }
        if (start < 0 || start > 0 && sql.charAt(tokens.get(start - 1).start()) == '\''
                || start > 0 && endsAtTimeZone(sql, tokens, start - 1)) {
            return null;
        }
        return new Span(tokens.get(start).start(), tokens.getLast().end());
    }

    /** Index of the token that starts the value whose last token is {@code last}, or -1 when none ends there. */
    private static int valueStart(String sql, List<Span> tokens, int last) {
        int j = last;
        while (j >= 0 && sql.charAt(tokens.get(j).start()) == ']') {
            j = opening(sql, tokens, j, '[') - 1;
        }
        if (j < 0) {
            return -1;
        }
        char first = sql.charAt(tokens.get(j).start());
        String word = word(sql, tokens.get(j));
        if (first == '\'') {
            return j > 0 && LITERAL_TYPES.contains(word(sql, tokens.get(j - 1))) ? j - 1 : -1;
        }
        if ("END".equals(word)) {
            return caseOpening(sql, tokens, j);
        }
        if (first == ')') {
            int open = opening(sql, tokens, j, '(');
            if (open > 0 && "GROUP".equals(word(sql, tokens.get(open - 1)))) {
                return -1;
            }
            if (open <= 0 || !isName(sql, tokens.get(open - 1)) || endsAtTimeZone(sql, tokens, open - 1)
                    || NO_VALUE_KEYWORDS.contains(word(sql, tokens.get(open - 1)))
                    || CALL_SUFFIXES.contains(word(sql, tokens.get(open - 1)))) {
                return open;
            }
            j = open - 1;
        } else if (!isName(sql, tokens.get(j)) || NO_VALUE_KEYWORDS.contains(word)) {
            return -1;
        }
        while (j >= 2 && sql.charAt(tokens.get(j - 1).start()) == '.') {
            if (!isName(sql, tokens.get(j - 2))) {
                return valueStart(sql, tokens, j - 2);
            }
            j -= 2;
        }
        return j;
    }

    /** Whether the token {@code zone} is the last word of an {@code AT TIME ZONE}, not a column of that name. */
    private static boolean endsAtTimeZone(String sql, List<Span> tokens, int zone) {
        return zone >= 3 && "ZONE".equals(word(sql, tokens.get(zone))) && "TIME".equals(word(sql, tokens.get(zone - 1)))
                && "AT".equals(word(sql, tokens.get(zone - 2)));
    }

    /** The words, quoted names, literals and other characters of {@code sql} before {@code end}, comments aside. */
    static List<Span> tokens(String sql, int end) {
        List<Span> tokens = new ArrayList<>();
        int i = 0;
        while (i < end) {
            char c = sql.charAt(i);
            int skipped = skipLiteralOrComment(sql, i);
            if (skipped > i) {
                if (c == '\'' || c == '"' || c == '`') {
                    tokens.add(new Span(i, skipped));
                }
                i = skipped;
            } else if (Character.isWhitespace(c)) {
                i++;
            } else {
                int last = i + 1;
                while (isIdentifierChar(c) && last < end && isIdentifierChar(sql.charAt(last))) {
                    last++;
                }
                tokens.add(new Span(i, last));
                i = last;
            }
        }
        return tokens;
    }

    /** Index of the token that opens, with {@code opener}, the bracket the token {@code close} closes, or -1. */
    private static int opening(String sql, List<Span> tokens, int close, char opener) {
        char closer = sql.charAt(tokens.get(close).start());
        int depth = 0;
        for (int j = close; j >= 0; j--) {
            char c = sql.charAt(tokens.get(j).start());
            if (c == closer) {
                depth++;
            } else if (c == opener && --depth == 0) {
                return j;
            }
        }
        return -1;
    }

    /** Index of the {@code CASE} that the {@code END} at the token {@code end} closes, or -1. */
    private static int caseOpening(String sql, List<Span> tokens, int end) {
        int depth = 0;
        for (int j = end; j >= 0; j--) {
            String word = word(sql, tokens.get(j));
            if ("END".equals(word)) {
                depth++;
            } else if ("CASE".equals(word) && --depth == 0) {
                return j;
            }
        }
        return -1;
    }

    /** The token in upper case when it is a bare word, empty otherwise. */
    static String word(String sql, Span token) {
        char first = sql.charAt(token.start());
        return isIdentifierChar(first) && !Character.isDigit(first)
                ? sql.substring(token.start(), token.end()).toUpperCase(Locale.ROOT)
                : "";
    }

    /** Whether the token is a bare word or a quoted identifier. */
    static boolean isName(String sql, Span token) {
        char first = sql.charAt(token.start());
        return first == '"' || first == '`' || !word(sql, token).isEmpty();
    }

    /**
     * The zone a call of the {@link #ZONE_PRODUCERS} function {@code name} with {@code arguments} names in a
     * literal, as written; null when it names none.
     */
    private static String zoneLiteral(String name, String arguments) {
        List<String> values = splitTopLevel(arguments, true).stream()
                .map(argument -> withoutComments(argument).strip())
                .toList();
        boolean parsed = FROM_ISO8601_TIMESTAMP.equals(name);
        if (values.size() != (parsed ? 1 : 2) || !isStringLiteral(values.getLast())) {
            return null;
        }
        String text = values.getLast().substring(1, values.getLast().length() - 1);
        Matcher offset = ISO_8601_OFFSET.matcher(text);
        String zone = !parsed ? text : offset.find() ? offset.group(1) : "";
        return ZONE_NAME.matcher(zone).matches() ? zone : null;
    }

    /** Index of the last string literal of {@code text}, comments aside; -1 when it has none. */
    private static int lastLiteral(String text) {
        int last = -1;
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '\'') {
                last = i;
            }
            i = Math.max(i + 1, skipLiteralOrComment(text, i));
        }
        return last;
    }

    /**
     * {@code zone} by the name Athena shows it under: {@code UTC} for each of {@link #UTC_NAMES} and an offset of
     * zero, and {@code +09:00} for every spelling of that offset, {@code UTC+9}, {@code +0900} and
     * {@code Etc/GMT-9} among them, the last with the sign reversed. Any other name is as the zone
     * database spells it, and as written when this JVM does not know it.
     */
    private static String canonicalZone(String zone) {
        String upper = zone.toUpperCase(Locale.ROOT);
        if (UTC_NAMES.contains(upper)) {
            return UTC;
        }
        Matcher offset = ZONE_OFFSET_NAME.matcher(upper);
        if (!offset.matches()) {
            return ZonedTimestampTypes.databaseSpelling(zone).orElse(zone);
        }
        String hours = offset.group(3) == null ? offset.group(4) : "0" + offset.group(3);
        String time = hours + ":" + (offset.group(5) == null ? "00" : offset.group(5));
        if ("00:00".equals(time)) {
            return UTC;
        }
        boolean east = "+".equals(offset.group(2)) != ETC_GMT.equals(offset.group(1));
        return (east ? "+" : "-") + time;
    }

    /** A stretch of a statement's text, from {@code start} to just before {@code end}. */
    record Span(int start, int end) {
    }

    /** An expression giving an instant, and one giving the zone it is to be written in. */
    private record ZonedValue(String instant, String zone) {
    }

    /**
     * The {@code to_iso8601} call starting at {@code i} whose argument is written with its zone, rewritten to
     * write the value in that zone; null for anything else.
     *
     * <p>Trino's zoned timestamp carries its zone and {@code to_iso8601} writes the zone's wall time and offset:
     *
     * <pre>to_iso8601(with_timezone(TIMESTAMP '2026-12-04 15:00:00', 'Asia/Tokyo'))  2026-12-04T15:00:00.000+09:00</pre>
     *
     * DuckDB's holds the instant alone, so the {@code to_iso8601} macro can only write UTC. Where the argument
     * itself names the zone, the call becomes {@code floci_to_iso8601_zoned(instant, zone)}, which is given both:
     * <ul>
     *   <li>{@code with_timezone(x, z)}: zone {@code z}, a literal or any other expression;</li>
     *   <li>{@code from_iso8601_timestamp(s)}: the {@code +hh:mm} or {@code -hh:mm} that ends {@code s}, and
     *       otherwise UTC;</li>
     *   <li>{@code at_timezone(x, z)} and {@code x AT TIME ZONE z}: zone {@code z}, and for the instant the same
     *       value at zone {@code UTC}, the one zone at which the {@code timezone} macro's answer is the instant
     *       itself rather than the zone's wall time.</li>
     * </ul>
     * Comments and parentheses around the argument are dropped first. The operator form is taken only when the
     * text on each side of its last {@code AT TIME ZONE} is one operand (see {@link #isOperand}), since the
     * operator binds tighter than any other: {@code a + b AT TIME ZONE z} zones {@code b} alone.
     *
     * An argument that {@link #withMixedZonesPaired} carries with its zone is written from that.
     *
     * <p>Any other argument is left to the {@code to_iso8601} macro, which writes UTC: a column, an alias, or a
     * producer under another function or operator ({@code with_timezone(x, z) + INTERVAL '1' DAY}).
     *
     * <p>In a grouped query the argument may be a grouping expression, outside which DuckDB lets no column be
     * named. So there the call is rewritten only where the rewrite names none: {@code with_timezone} with a
     * literal zone, which keeps the expression as written, and {@code from_iso8601_timestamp} of a literal. The
     * call is in a grouped query when {@code enclosingGrouped} says the text around {@code sql} is, or when a
     * {@code GROUP BY} of {@code sql} governs it (see {@link #groupedAt}).
     */
    private static Rewrite zonedToIso8601(String sql, int i, boolean enclosingGrouped) {
        int close = callClose(sql, i, TO_ISO8601);
        if (close < 0) {
            return null;
        }
        int open = skipSpaceAndComments(sql, i + TO_ISO8601.length());
        boolean grouped = enclosingGrouped || groupedAt(sql, i);
        String argument = withoutEnclosingParentheses(withoutComments(sql.substring(open + 1, close)));
        List<String> carried = callArguments(argument, FLOCI_ZONED_TIME);
        if (carried != null) {
            return new Rewrite("floci_zoned_iso8601(" + withZonedToIso8601(carried.getFirst(), grouped) + ")", close + 1);
        }
        ZonedValue value = zonedValue(argument, grouped);
        if (value == null) {
            return null;
        }
        return new Rewrite("floci_to_iso8601_zoned(" + withZonedToIso8601(value.instant(), grouped) + ", "
                + withZonedToIso8601(value.zone(), grouped) + ")", close + 1);
    }

    /**
     * {@code sql} with each {@code to_iso8601} that {@link #zonedToIso8601} rewrites given its zone;
     * {@code grouped} says whether {@code sql} is text taken from inside a grouped query.
     */
    private static String withZonedToIso8601(String sql, boolean grouped) {
        return rewriteOutsideLiterals(sql, i -> zonedToIso8601(sql, i, grouped));
    }

    /** {@code sql} with what {@code rewrite} gives at each position outside literals and comments, null for none. */
    private static String rewriteOutsideLiterals(String sql, IntFunction<Rewrite> rewrite) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        while (i < sql.length()) {
            int skipped = skipLiteralOrComment(sql, i);
            if (skipped > i) {
                out.append(sql, i, skipped);
                i = skipped;
                continue;
            }
            Rewrite rewritten = rewrite.apply(i);
            if (rewritten != null) {
                out.append(rewritten.text());
                i = rewritten.end();
                continue;
            }
            out.append(sql.charAt(i));
            i++;
        }
        return out.toString();
    }

    /**
     * Whether a {@code GROUP BY} of {@code sql} governs the position {@code at}: one written outside every
     * parenthesis, or inside parentheses that enclose {@code at} too. That is the query the position is in and
     * each query around it, whose columns a subquery may name, and not a subquery beside or below it.
     */
    private static boolean groupedAt(String sql, int at) {
        Deque<Integer> open = new ArrayDeque<>();
        int i = 0;
        while (i < sql.length()) {
            int skipped = skipLiteralOrComment(sql, i);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            char c = sql.charAt(i);
            if (c == '(') {
                open.push(i);
            } else if (c == ')' && !open.isEmpty()) {
                open.pop();
            } else if (keywordsEnd(sql, i, GROUP_BY) > i && (open.isEmpty() || encloses(sql, open.peek(), at))) {
                return true;
            }
            i++;
        }
        return false;
    }

    /** Whether the parenthesis opening at {@code open} holds the position {@code at}; one never closed does. */
    private static boolean encloses(String sql, int open, int at) {
        int close = matchingParen(sql, open);
        return open < at && (close < 0 || at < close);
    }

    /** Whether {@code text} is one string literal. */
    private static boolean isStringLiteral(String text) {
        return text.startsWith("'") && closedQuote(text, 0) && skipQuoted(text, 0) == text.length();
    }

    /**
     * The instant and the zone of {@code expression} when it is written with its zone, and when the two name no
     * column a {@code grouped} statement's grouping expression might leave out; null otherwise.
     */
    private static ZonedValue zonedValue(String expression, boolean grouped) {
        List<String> withTimezone = callArguments(expression, "WITH_TIMEZONE");
        if (withTimezone != null) {
            return withTimezone.size() == 2 && (!grouped || isStringLiteral(withTimezone.get(1)))
                    ? new ZonedValue(expression, withTimezone.get(1))
                    : null;
        }
        List<String> parsed = callArguments(expression, FROM_ISO8601_TIMESTAMP);
        if (parsed != null) {
            return parsed.size() == 1 && (!grouped || isStringLiteral(parsed.get(0)))
                    ? new ZonedValue(expression, "floci_iso8601_zone(" + parsed.get(0) + ")")
                    : null;
        }
        if (grouped) {
            return null;
        }
        List<String> atTimezone = callArguments(expression, "AT_TIMEZONE");
        if (atTimezone != null) {
            return atTimezone.size() == 2
                    ? new ZonedValue("at_timezone(" + atTimezone.get(0) + ", 'UTC')", atTimezone.get(1))
                    : null;
        }
        int at = lastTopLevel(expression, i -> keywordsEnd(expression, i, AT_TIME_ZONE) > i);
        if (at < 0) {
            return null;
        }
        String operand = expression.substring(0, at).strip();
        String zone = expression.substring(keywordsEnd(expression, at, AT_TIME_ZONE)).strip();
        return isOperand(operand) && isOperand(zone)
                ? new ZonedValue("at_timezone(" + operand + ", 'UTC')", zone)
                : null;
    }

    /**
     * The arguments of {@code expression}, each stripped, when it is one call of the function {@code name} and
     * none of them is empty; null otherwise.
     */
    private static List<String> callArguments(String expression, String name) {
        int close = callClose(expression, 0, name);
        if (close < 0 || close < expression.length() - 1) {
            return null;
        }
        int open = skipSpaceAndComments(expression, name.length());
        List<String> arguments = splitTopLevel(expression.substring(open + 1, close), true).stream()
                .map(String::strip).toList();
        return arguments.stream().noneMatch(String::isEmpty) ? arguments : null;
    }

    /**
     * Index of the {@code )} that closes a call of the function {@code name} whose name starts at {@code i}, or
     * -1 when none starts there. A name that ends a longer one, or a qualified one ({@code schema.unnest}), is
     * some other function; spaces and comments may stand between the name and its {@code (}.
     */
    private static int callClose(String sql, int i, String name) {
        if (!sql.regionMatches(true, i, name, 0, name.length())
                || i > 0 && (isIdentifierChar(sql.charAt(i - 1)) || sql.charAt(i - 1) == '.')) {
            return -1;
        }
        int open = skipSpaceAndComments(sql, i + name.length());
        return open < sql.length() && sql.charAt(open) == '(' ? matchingParen(sql, open) : -1;
    }

    /** {@code expression} stripped, and without the parentheses that enclose all of it. */
    private static String withoutEnclosingParentheses(String expression) {
        String inner = expression.strip();
        while (inner.startsWith("(") && matchingParen(inner, 0) == inner.length() - 1) {
            inner = inner.substring(1, inner.length() - 1).strip();
        }
        return inner;
    }

    /**
     * Index just past the {@code keywords} that start at {@code i}, or {@code i} when they do not start there:
     * whole words in that order, in either case, with spaces or comments between one and the next.
     */
    private static int keywordsEnd(String text, int i, List<String> keywords) {
        int end = i;
        for (String keyword : keywords) {
            int start = end == i ? i : skipSpaceAndComments(text, end);
            boolean spaced = end == i ? i == 0 || !isIdentifierChar(text.charAt(i - 1)) : start > end;
            if (!spaced || !text.regionMatches(true, start, keyword, 0, keyword.length())) {
                return i;
            }
            end = start + keyword.length();
        }
        return end < text.length() && isIdentifierChar(text.charAt(end)) ? i : end;
    }

    /**
     * Whether comment-free {@code text} can only be one operand of {@code AT TIME ZONE}: outside its literals,
     * quoted names, parentheses and square brackets it holds names, dots and spaces alone, and no word that is
     * an operator or part of a {@code CASE}. So a literal ({@code TIMESTAMP '...'}, {@code 'Asia/Tokyo'}), a
     * column, a call, an array element ({@code created[1]}) and another {@code AT TIME ZONE} are, and
     * {@code a + b} is not.
     */
    private static boolean isOperand(String text) {
        if (text.isEmpty()) {
            return false;
        }
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            int skipped = skipLiteralOrComment(text, i);
            if (skipped > i) {
                i = skipped;
            } else if (c == '(' || c == '[') {
                int close = matchingClose(text, i, c, c == '(' ? ')' : ']');
                if (close < 0) {
                    return false;
                }
                i = close + 1;
            } else if (isIdentifierChar(c)) {
                int end = identifierEnd(text, i);
                if (OPERATOR_KEYWORDS.contains(text.substring(i, end).toUpperCase(Locale.ROOT))) {
                    return false;
                }
                i = end;
            } else if (Character.isWhitespace(c) || c == '.') {
                i++;
            } else {
                return false;
            }
        }
        return true;
    }

    /**
     * The index of the first character at or after {@code i} that is neither whitespace nor in a comment.
     * {@link AthenaIcebergStatements} finds where a statement starts with it.
     */
    static int skipSpaceAndComments(String sql, int i) {
        while (i < sql.length()) {
            if (Character.isWhitespace(sql.charAt(i))) {
                i++;
            } else if (sql.startsWith("--", i) || sql.startsWith("/*", i)) {
                i = skipLiteralOrComment(sql, i);
            } else {
                break;
            }
        }
        return i;
    }

    /**
     * The index just past the bare or double-quoted identifier at {@code i}, or {@code i} when none starts there.
     * A double quote that never closes starts none, so neither an {@code UNNEST} alias nor a table name can run on
     * to the end of the query. {@link AthenaIcebergStatements} reads the table a statement writes with it.
     */
    static int identifierEnd(String sql, int i) {
        if (i < sql.length() && sql.charAt(i) == '"') {
            // Not skipQuoted, which runs to the end of an unclosed quote rather than reporting it.
            int j = i + 1;
            while (j < sql.length()) {
                if (sql.charAt(j) == '"') {
                    if (j + 1 < sql.length() && sql.charAt(j + 1) == '"') {
                        j += 2;
                        continue;
                    }
                    return j + 1;
                }
                j++;
            }
            return i;
        }
        int end = i;
        while (end < sql.length() && isIdentifierChar(sql.charAt(end))) {
            end++;
        }
        return end;
    }

    /**
     * {@code literal}, a SQL string holding a Trino JSONPath made of member names ({@code .a},
     * {@code ["a b"]}) and array indexes, as a SQL string holding the JSON Pointer to the same value;
     * null for anything else, a wildcard, a filter or a computed path included.
     */
    static String jsonPointerLiteral(String literal) {
        if (literal.length() < 2 || literal.charAt(0) != '\'' || literal.charAt(literal.length() - 1) != '\''
                || skipLiteralOrComment(literal, 0) != literal.length()) {
            return null;
        }
        String path = literal.substring(1, literal.length() - 1).replace("''", "'").trim();
        if (!path.startsWith("$")) {
            return null;
        }
        StringBuilder pointer = new StringBuilder();
        int i = 1;
        while (i < path.length()) {
            char c = path.charAt(i);
            if (c == '.') {
                int end = i + 1;
                while (end < path.length() && (Character.isLetterOrDigit(path.charAt(end)) || path.charAt(end) == '_')) {
                    end++;
                }
                if (end == i + 1) {
                    return null;
                }
                pointer.append('/').append(pointerToken(path.substring(i + 1, end)));
                i = end;
            } else if (c == '[') {
                int end = path.indexOf(']', i);
                String member = end < 0 ? null : bracketMember(path, i + 1);
                if (member != null) {
                    pointer.append('/').append(pointerToken(member));
                    i = bracketMemberEnd(path, i + 1);
                } else if (end > i + 1 && path.substring(i + 1, end).trim().chars().allMatch(Character::isDigit)) {
                    pointer.append('/').append(path.substring(i + 1, end).trim());
                    i = end + 1;
                } else {
                    return null;
                }
            } else {
                return null;
            }
            if (i < 0) {
                return null;
            }
        }
        return "'" + pointer.toString().replace("'", "''") + "'";
    }

    /** The name of a {@code ["..."]} member starting at {@code start}, its escapes undone, or null. */
    private static String bracketMember(String path, int start) {
        int i = start;
        while (i < path.length() && Character.isWhitespace(path.charAt(i))) {
            i++;
        }
        if (i >= path.length() || path.charAt(i) != '"') {
            return null;
        }
        StringBuilder name = new StringBuilder();
        for (i++; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '\\' && i + 1 < path.length()) {
                name.append(path.charAt(++i));
            } else if (c == '"') {
                return name.toString();
            } else {
                name.append(c);
            }
        }
        return null;
    }

    /** Index just past the {@code ]} closing a {@code ["..."]} member starting at {@code start}, or -1. */
    private static int bracketMemberEnd(String path, int start) {
        int i = path.indexOf('"', start) + 1;
        while (i < path.length() && path.charAt(i) != '"') {
            i += path.charAt(i) == '\\' ? 2 : 1;
        }
        int close = i + 1;
        while (close < path.length() && Character.isWhitespace(path.charAt(close))) {
            close++;
        }
        return close < path.length() && path.charAt(close) == ']' ? close + 1 : -1;
    }

    private static String pointerToken(String name) {
        return name.replace("~", "~0").replace("/", "~1");
    }

    /** A Trino type name in DuckDB's syntax, whose types with a time zone take no precision. */
    static String translateType(String type) {
        Matcher postfix = POSTFIX_ARRAY_TYPE.matcher(type);
        if (postfix.matches()) {
            return translateType(postfix.group(1)) + "[]";
        }
        Matcher multiWord = MULTI_WORD_TYPE.matcher(type);
        if (multiWord.matches() && multiWord.group(2) != null && multiWord.group(3) == null) {
            return multiWord.group(1) + type.substring(multiWord.end(2));
        }
        int open = firstGenericOpen(type);
        if (open < 0) {
            return type;
        }
        String head = type.substring(0, open).trim().toUpperCase(Locale.ROOT);
        int close = matchingGenericClose(type, open);
        if (close != type.length() - 1) {
            return type;
        }
        List<String> parameters = splitTopLevel(type.substring(open + 1, close), false);
        return switch (head) {
            case "ARRAY" -> parameters.size() == 1 ? translateType(parameters.getFirst().trim()) + "[]" : type;
            case "MAP" -> parameters.size() == 2
                    ? "MAP(" + translateType(parameters.get(0).trim()) + ", " + translateType(parameters.get(1).trim()) + ")"
                    : type;
            case "ROW" -> rowType(parameters);
            default -> type;
        };
    }

    private static String rowType(List<String> fields) {
        List<String> translated = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            String field = fields.get(i).trim();
            // As Trino reads it, "bigint array" is a type alone and "a bigint array" has a name.
            String element = field;
            for (Matcher array = POSTFIX_ARRAY_TYPE.matcher(element); array.matches();
                    array = POSTFIX_ARRAY_TYPE.matcher(element)) {
                element = array.group(1);
            }
            int nameEnd = nameEnd(element);
            boolean unnamed = nameEnd < 0 || MULTI_WORD_TYPE.matcher(element).matches()
                    || element.substring(nameEnd).trim().startsWith("<")
                    || element.substring(nameEnd).trim().startsWith("(");
            translated.add(unnamed
                    ? "field" + i + " " + translateType(field)
                    : field.substring(0, nameEnd) + " " + translateType(field.substring(nameEnd).trim()));
        }
        return "STRUCT(" + String.join(", ", translated) + ")";
    }

    /** End of a ROW field's name: after a quoted name, or at the first whitespace; -1 for a lone type. */
    private static int nameEnd(String field) {
        if (field.startsWith("\"")) {
            int end = skipQuoted(field, 0);
            return end < field.length() ? end : -1;
        }
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (c == '<' || c == '(') {
                return -1;
            }
            if (Character.isWhitespace(c)) {
                return i;
            }
        }
        return -1;
    }

    /** The CAST or path-taking function whose name starts at {@code i} and is followed by {@code (}, or null. */
    private static String functionAt(String sql, int i) {
        if (i > 0 && isIdentifierChar(sql.charAt(i - 1))) {
            return null;
        }
        for (List<String> names : List.of(CAST_FUNCTIONS, PATH_FUNCTIONS, List.of(DATE_PARSE))) {
            for (String name : names) {
                if (sql.regionMatches(true, i, name, 0, name.length())) {
                    int j = skipSpaceAndComments(sql, i + name.length());
                    if (j < sql.length() && sql.charAt(j) == '(') {
                        return name;
                    }
                }
            }
        }
        return null;
    }

    private static int matchingParen(String sql, int open) {
        return matchingClose(sql, open, '(', ')');
    }

    /**
     * Index of the {@code closer} that closes the {@code opener} at {@code open}, counting the pairs nested in
     * between and passing over literals and comments, or -1.
     */
    private static int matchingClose(String sql, int open, char opener, char closer) {
        int depth = 0;
        int i = open;
        while (i < sql.length()) {
            int skipped = skipLiteralOrComment(sql, i);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            char c = sql.charAt(i);
            if (c == opener) {
                depth++;
            } else if (c == closer && --depth == 0) {
                return i;
            }
            i++;
        }
        return -1;
    }

    /** The last index outside parentheses, literals and comments at which {@code startsAt} holds, or -1. */
    private static int lastTopLevel(String text, IntPredicate startsAt) {
        int depth = 0;
        int found = -1;
        int i = 0;
        while (i < text.length()) {
            int skipped = skipLiteralOrComment(text, i);
            if (skipped > i) {
                i = skipped;
                continue;
            }
            char c = text.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && startsAt.test(i)) {
                found = i;
            }
            i++;
        }
        return found;
    }

    /** {@code text} with each comment outside literals and quoted identifiers turned into a space. */
    static String withoutComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            int skipped = skipLiteralOrComment(text, i);
            if (skipped > i) {
                boolean comment = text.startsWith("--", i) || text.startsWith("/*", i);
                out.append(comment ? " " : text.substring(i, skipped));
                i = skipped;
            } else {
                out.append(text.charAt(i));
                i++;
            }
        }
        return out.toString();
    }

    private static int skipLiteralOrComment(String sql, int i) {
        return skipLiteralOrComment(sql, i, false);
    }

    /**
     * Index just past the literal, quoted identifier or comment starting at {@code i}, or {@code i} when none
     * starts there. A backtick-quoted identifier is skipped like a double-quoted one: Trino's lexer reads it as
     * one token (and rejects it in a query), and Hive DDL names columns with it. A block comment ends at its
     * first {@code *}{@code /}, as in Trino, or, with {@code nestedComments}, at the one matching its opening,
     * as in DuckDB.
     */
    private static int skipLiteralOrComment(String sql, int i, boolean nestedComments) {
        char c = sql.charAt(i);
        if (c == '\'' || c == '"' || c == '`') {
            return skipQuoted(sql, i);
        }
        if (sql.startsWith("--", i)) {
            // A line comment ends at a carriage return as at a line feed, in Trino as in DuckDB.
            int end = i + 2;
            while (end < sql.length() && sql.charAt(end) != '\n' && sql.charAt(end) != '\r') {
                end++;
            }
            return end < sql.length() ? end + 1 : sql.length();
        }
        if (sql.startsWith("/*", i) && !nestedComments) {
            int end = sql.indexOf("*/", i + 2);
            return end < 0 ? sql.length() : end + 2;
        }
        if (sql.startsWith("/*", i)) {
            int depth = 0;
            int j = i;
            while (j < sql.length()) {
                if (sql.startsWith("/*", j)) {
                    depth++;
                    j += 2;
                } else if (sql.startsWith("*/", j)) {
                    j += 2;
                    if (--depth == 0) {
                        return j;
                    }
                } else {
                    j++;
                }
            }
            return sql.length();
        }
        return i;
    }

    /** Index just past the literal or quoted identifier starting at {@code i}, doubled quotes included. */
    private static int skipQuoted(String sql, int i) {
        char quote = sql.charAt(i);
        int j = i + 1;
        while (j < sql.length()) {
            if (sql.charAt(j) == quote) {
                if (j + 1 < sql.length() && sql.charAt(j + 1) == quote) {
                    j += 2;
                    continue;
                }
                return j + 1;
            }
            j++;
        }
        return sql.length();
    }

    private static int firstGenericOpen(String type) {
        int i = 0;
        while (i < type.length()) {
            char c = type.charAt(i);
            if (c == '"') {
                i = skipQuoted(type, i);
                continue;
            }
            if (c == '<' || c == '(') {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int matchingGenericClose(String type, int open) {
        int depth = 0;
        int i = open;
        while (i < type.length()) {
            char c = type.charAt(i);
            if (c == '"') {
                i = skipQuoted(type, i);
                continue;
            }
            if (c == '<' || c == '(') {
                depth++;
            } else if ((c == '>' || c == ')') && --depth == 0) {
                return i;
            }
            i++;
        }
        return -1;
    }

    /**
     * {@code parameters} split at its top-level commas, outside parentheses and brackets, skipping quoted
     * identifiers and, for function arguments, string literals and comments too.
     */
    static List<String> splitTopLevel(String parameters, boolean sql) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        int i = 0;
        while (i < parameters.length()) {
            char c = parameters.charAt(i);
            int skipped = sql ? skipLiteralOrComment(parameters, i) : c == '"' ? skipQuoted(parameters, i) : i;
            if (skipped > i) {
                i = skipped;
                continue;
            }
            if (c == '<' && !sql || c == '(' || c == '[') {
                depth++;
            } else if (c == '>' && !sql || c == ')' || c == ']') {
                depth--;
            } else if (c == ',' && depth == 0) {
                parts.add(parameters.substring(start, i));
                start = i + 1;
            }
            i++;
        }
        parts.add(parameters.substring(start));
        return parts;
    }

    private static boolean isIdentifierChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }
}

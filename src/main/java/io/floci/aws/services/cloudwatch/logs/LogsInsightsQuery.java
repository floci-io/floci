package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal CloudWatch Logs Insights query engine.
 *
 * <p>Implements the subset of the Logs Insights query language that clients use in practice:
 * <ul>
 *   <li>{@code fields a, b, ...}: projection (defaults to {@code @timestamp, @message})</li>
 *   <li>{@code filter <field> = 'v'} / {@code filter <field> != 'v'}: equality / inequality</li>
 *   <li>{@code filter ispresent(field)} and {@code filter field like /regex/}: presence and pattern matching</li>
 *   <li>{@code filter a = 'x' or b = 'y'}: any comparison matches; {@code or} in any case, with parentheses</li>
 *   <li>{@code stats count(*) by bin(1h)}: aggregation with optional grouping</li>
 *   <li>{@code sort <field> [asc|desc]}</li>
 *   <li>{@code dedup <field, ...>}: keep the first row per unique tuple (applied after sort)</li>
 *   <li>{@code limit N}</li>
 * </ul>
 * Fields may be the synthetic {@code @timestamp} / {@code @message} / {@code @ingestionTime} /
 * {@code @ptr}, or a dotted path into the JSON log message (e.g. {@code params.job_id}, {@code level}).
 *
 * <p>This is intentionally <em>not</em> a full Insights implementation: unsupported commands
 * (e.g. {@code parse}) and unsupported filter operators (e.g. {@code >=}) mark the query as unsupported
 * (see {@link #isUnsupported()}) rather than being
 * silently dropped, so the caller can fail the query instead of returning a result set that does
 * not correspond to what was asked. Pipes ({@code |}) inside quoted filter values or regular
 * expressions are respected and do not split the query into stages.
 */
final class LogsInsightsQuery {

    private static final Logger LOG = Logger.getLogger(LogsInsightsQuery.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final DateTimeFormatter TS_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
    // Possessive, so a long dotted path is matched in a loop rather than one stack frame per segment.
    private static final Pattern FIELD = Pattern.compile("[@A-Za-z_]\\w*(?:\\.\\w+)*+");
    private static final Pattern LIKE_FILTER = Pattern.compile(
            "(?i)^([@A-Za-z_]\\w*(?:\\.\\w+)*+)\\s+(not\\s+)?like\\s+(.+)$");
    private static final Pattern STATS_AGGREGATE = Pattern.compile(
            "(?i)^(count|count_distinct|countDistinct|latest)\\(\\s*(\\*|[@A-Za-z_]\\w*(?:\\.\\w+)*+)?\\s*\\)"
                    + "(?:\\s+as\\s+([@A-Za-z_]\\w*))?$"
    );
    private static final Pattern TIME_BIN = Pattern.compile("(?i)^bin\\(\\s*(\\d+)\\s*(ms|s|m|h)\\s*\\)$");
    private static final Pattern STATS_BY = Pattern.compile("(?i)\\s+by\\s+");

    private final List<String> fields = new ArrayList<>();
    private final List<List<Filter>> filters = new ArrayList<>();
    private String sortField;
    private boolean sortDesc;
    private List<String> dedupFields;
    private Integer limit;
    private StatsSpec stats;
    private boolean sortAfterStats;
    private String unsupportedReason;

    private enum FilterOp { EQUALS, NOT_EQUALS, PRESENT, LIKE, NOT_LIKE }

    // RE2J Pattern is qualified because java.util.regex.Pattern parses query syntax in this class.
    private record Filter(String field, FilterOp op, String value, boolean numeric,
                          com.google.re2j.Pattern regex) {}

    private enum AggregateOp { COUNT, COUNT_DISTINCT, LATEST }

    private record AggregateSpec(String name, AggregateOp op, String field) {}

    private record GroupSpec(String name, String field, long binMillis) {}

    private record StatsSpec(List<AggregateSpec> aggregates, List<GroupSpec> groups) {}

    record Evaluation(List<LinkedHashMap<String, String>> rows, long recordsMatched) {}

    private LogsInsightsQuery() {}

    static LogsInsightsQuery parse(String queryString) {
        LogsInsightsQuery q = new LogsInsightsQuery();
        if (queryString != null) {
            for (String rawStage : splitStages(queryString)) {
                String stage = rawStage.trim();
                if (stage.isEmpty()) {
                    q.noteUnsupported("Empty query stage");
                    continue;
                }
                String[] parts = stage.split("\\s+", 2);
                String cmd = parts[0].toLowerCase();
                String args = parts.length > 1 ? parts[1].trim() : "";
                q.applyStage(cmd, args);
            }
        }
        if (q.fields.isEmpty()) {
            q.fields.add("@timestamp");
            q.fields.add("@message");
        }
        return q;
    }

    /**
     * Whether the query contains a command or filter expression this engine cannot evaluate.
     * Such a query must not be executed as if the unsupported stage were absent: the caller
     * (see {@link #getUnsupportedReason()}) should fail the query rather than return a result
     * set that silently omits it.
     */
    boolean isUnsupported() {
        return unsupportedReason != null;
    }

    /** The first unsupported command or filter expression encountered, or {@code null} if none. */
    String getUnsupportedReason() {
        return unsupportedReason;
    }

    /**
     * Split a query into pipeline stages on {@code |} outside quoted text (so {@code filter x = 'a|b'}
     * stays one stage).
     */
    private static List<String> splitStages(String query) {
        List<String> stages = new ArrayList<>();
        int start = 0;
        for (int i = unquoted(query, 0); i < query.length(); i = unquoted(query, i + 1)) {
            if (query.charAt(i) == '|') {
                stages.add(query.substring(start, i));
                start = i + 1;
            }
        }
        stages.add(query.substring(start));
        return stages;
    }

    /**
     * The first index at or after {@code from} outside quoted text and slash-delimited regexes,
     * or {@code s.length()}. Escaped quotes are not interpreted; an unclosed quote runs to the end.
     */
    private static int unquoted(String s, int from) {
        int i = from;
        while (i < s.length() && (s.charAt(i) == '\'' || s.charAt(i) == '"')) {
            int close = s.indexOf(s.charAt(i), i + 1);
            i = close < 0 ? s.length() : close + 1;
        }
        while (i < s.length() && s.charAt(i) == '/' && i > 0 && Character.isWhitespace(s.charAt(i - 1))) {
            int close = firstUnescapedSlash(s, i + 1);
            i = close >= 0 ? close + 1 : s.length();
        }
        return i;
    }

    /** First unescaped slash at or after {@code from}, or -1 when none exists. */
    private static int firstUnescapedSlash(String s, int from) {
        boolean escaped = false;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' && !escaped) {
                return i;
            }
            escaped = c == '\\' && !escaped;
        }
        return -1;
    }

    private void applyStage(String cmd, String args) {
        switch (cmd) {
            case "fields", "display" -> {
                if (stats != null) {
                    noteUnsupported("Fields after stats are unsupported");
                } else {
                    splitCsv(args, fields);
                }
            }
            case "filter", "where" -> {
                List<Filter> anyOf = stats == null ? parseDisjunction(args) : null;
                if (anyOf != null) {
                    filters.add(anyOf);
                } else {
                    noteUnsupported("Unsupported filter expression: " + args);
                }
            }
            case "sort", "order" -> {
                String[] s = args.split("\\s+");
                if (s.length > 0 && !s[0].isEmpty()) {
                    sortField = s[0].trim();
                    sortDesc = s.length > 1 && s[1].trim().equalsIgnoreCase("desc");
                    sortAfterStats = stats != null;
                } else {
                    noteUnsupported("Sort command is missing its field");
                }
            }
            case "dedup" -> {
                if (stats != null) {
                    noteUnsupported("Dedup after stats is unsupported");
                }
                dedupFields = new ArrayList<>();
                splitCsv(args, dedupFields);
                if (dedupFields.isEmpty()) {
                    noteUnsupported("Dedup command is missing its field(s): " + args);
                }
            }
            case "limit" -> {
                try {
                    limit = Integer.parseInt(args.trim());
                } catch (NumberFormatException e) {
                    noteUnsupported("Invalid limit argument: " + args);
                }
            }
            case "stats" -> {
                if (stats != null || sortField != null || limit != null || dedupFields != null
                        || (stats = parseStats(args)) == null) {
                    noteUnsupported("Unsupported stats expression: " + args);
                }
            }
            default -> noteUnsupported("Unsupported command: " + cmd);
        }
    }

    private static StatsSpec parseStats(String args) {
        Matcher byClause = STATS_BY.matcher(args);
        int byStart = -1;
        int byEnd = -1;
        while (byClause.find()) {
            byStart = byClause.start();
            byEnd = byClause.end();
        }
        String aggregateText = byStart < 0 ? args : args.substring(0, byStart);
        String groupText = byStart < 0 ? "" : args.substring(byEnd);
        List<String> aggregateTokens = new ArrayList<>();
        splitCsv(aggregateText, aggregateTokens);
        if (aggregateTokens.isEmpty()) {
            return null;
        }
        List<AggregateSpec> aggregates = new ArrayList<>();
        Set<String> outputNames = new HashSet<>();
        for (String token : aggregateTokens) {
            Matcher match = STATS_AGGREGATE.matcher(token);
            if (!match.matches()) {
                return null;
            }
            String function = match.group(1).toLowerCase(Locale.ROOT);
            String field = match.group(2);
            AggregateOp op = switch (function) {
                case "count" -> AggregateOp.COUNT;
                case "count_distinct", "countdistinct" -> AggregateOp.COUNT_DISTINCT;
                default -> AggregateOp.LATEST;
            };
            if (op != AggregateOp.COUNT && (field == null || field.equals("*"))) {
                return null;
            }
            String name = match.group(3) != null ? match.group(3) : token;
            if (!outputNames.add(name)) {
                return null;
            }
            aggregates.add(new AggregateSpec(name, op, field));
        }
        List<GroupSpec> groups = new ArrayList<>();
        if (byStart >= 0) {
            List<String> groupTokens = new ArrayList<>();
            splitCsv(groupText, groupTokens);
            if (groupTokens.isEmpty()) {
                return null;
            }
            for (String token : groupTokens) {
                if (!outputNames.add(token)) {
                    return null;
                }
                Matcher bin = TIME_BIN.matcher(token);
                if (bin.matches()) {
                    long amount;
                    try {
                        amount = Long.parseLong(bin.group(1));
                    } catch (NumberFormatException e) {
                        return null;
                    }
                    long unit = switch (bin.group(2).toLowerCase(Locale.ROOT)) {
                        case "ms" -> 1L;
                        case "s" -> 1000L;
                        case "m" -> 60_000L;
                        default -> 3_600_000L;
                    };
                    long cap = switch (bin.group(2).toLowerCase(Locale.ROOT)) {
                        case "ms" -> 1000L;
                        case "s", "m" -> 60L;
                        default -> 24L;
                    };
                    if (amount <= 0) {
                        return null;
                    }
                    groups.add(new GroupSpec(token, "@timestamp", Math.min(amount, cap) * unit));
                } else if (FIELD.matcher(token).matches()) {
                    groups.add(new GroupSpec(token, token, 0));
                } else {
                    return null;
                }
            }
        }
        return new StatsSpec(aggregates, groups);
    }

    /**
     * Record the first unsupported command or filter expression the query contains. Only the
     * first is kept: it is enough to fail the whole query, and later stages may reference fields
     * or state the earlier failure never let this engine establish.
     */
    private void noteUnsupported(String reason) {
        LOG.warnv("Logs Insights query contains unsupported syntax, failing the query: {0}", reason);
        if (unsupportedReason == null) {
            unsupportedReason = reason;
        }
    }

    private static void splitCsv(String args, List<String> target) {
        for (String token : args.split(",")) {
            String t = token.trim();
            if (!t.isEmpty()) {
                target.add(t);
            }
        }
    }

    /**
     * Parse comparisons joined with {@code or} (any case), optionally grouped in parentheses.
     * Returns {@code null} when any term is not a single supported comparison.
     */
    private static List<Filter> parseDisjunction(String expr) {
        String body = stripGroup(expr.trim());
        List<String> terms = splitOr(body);
        if (terms.size() == 1) {
            Filter f = parseFilter(body);
            return f != null ? List.of(f) : null;
        }
        List<Filter> anyOf = new ArrayList<>();
        for (String term : terms) {
            List<Filter> part = parseDisjunction(term);
            if (part == null) {
                return null;
            }
            anyOf.addAll(part);
        }
        return anyOf;
    }

    /** Remove parentheses that enclose the whole expression. */
    private static String stripGroup(String expr) {
        String s = expr;
        while (s.startsWith("(") && closingParen(s) == s.length() - 1) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /** Index of the parenthesis closing the one at index 0, ignoring quoted text, or -1. */
    private static int closingParen(String s) {
        int depth = 0;
        for (int i = unquoted(s, 0); i < s.length(); i = unquoted(s, i + 1)) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /** Split on the word {@code or} (any case) outside quotes and parentheses. */
    private static List<String> splitOr(String s) {
        List<String> terms = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = unquoted(s, 0); i < s.length(); i = unquoted(s, i + 1)) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && s.regionMatches(true, i, "or", 0, 2)
                    && (i == 0 || isDelimiter(s.charAt(i - 1)))
                    && (i + 2 == s.length() || isDelimiter(s.charAt(i + 2)))) {
                terms.add(s.substring(start, i));
                start = i + 2;
            }
        }
        terms.add(s.substring(start));
        return terms;
    }

    private static boolean isDelimiter(char c) {
        return Character.isWhitespace(c) || c == '\'' || c == '"' || c == '(' || c == ')';
    }

    private static Filter parseFilter(String expr) {
        String body = expr.trim();
        if (body.regionMatches(true, 0, "ispresent(", 0, 10) && body.endsWith(")")) {
            String field = body.substring(10, body.length() - 1).trim();
            return FIELD.matcher(field).matches() ? new Filter(field, FilterOp.PRESENT, null, false, null) : null;
        }
        Matcher like = LIKE_FILTER.matcher(body);
        if (like.matches()) {
            String raw = like.group(3).trim();
            boolean negate = like.group(2) != null;
            if (raw.length() >= 2 && raw.startsWith("/") && raw.endsWith("/")) {
                if (firstUnescapedSlash(raw, 1) != raw.length() - 1) {
                    return null;
                }
                try {
                    return new Filter(like.group(1), negate ? FilterOp.NOT_LIKE : FilterOp.LIKE,
                            null, false, com.google.re2j.Pattern.compile(raw.substring(1, raw.length() - 1)));
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
            if (raw.startsWith("'") || raw.startsWith("\"")) {
                String value = literal(raw);
                return value != null && raw.indexOf('\\') < 0
                        ? new Filter(like.group(1), negate ? FilterOp.NOT_LIKE : FilterOp.LIKE,
                        value, false, null) : null;
            }
            return null;
        }
        // Take the leftmost operator outside quoted text, checking '!=' / '==' before '=', so an
        // operator inside a quoted literal (e.g. filter x = 'a==b') is not mistaken for the real one.
        for (int i = unquoted(expr, 0); i < expr.length(); i = unquoted(expr, i + 1)) {
            char c = expr.charAt(i);
            if (expr.startsWith(">=", i) || expr.startsWith("<=", i) || expr.startsWith("=~", i)) {
                // The '=' in >=, <= and =~ would be read as equality below, mangling the field
                // (>=, <=) or the value (=~) into a dead match; stop so they warn instead.
                break;
            } else if (i > 0) {
                String op = expr.startsWith("!=", i) ? "!="
                        : expr.startsWith("==", i) ? "=="
                        : c == '=' ? "="
                        : null;
                if (op != null) {
                    String field = expr.substring(0, i).trim();
                    String raw = expr.substring(i + op.length()).trim();
                    String value = literal(raw);
                    if (value == null || raw.indexOf('\\') >= 0 || !FIELD.matcher(field).matches()) {
                        return null;
                    }
                    return new Filter(field, op.equals("!=") ? FilterOp.NOT_EQUALS : FilterOp.EQUALS,
                            value, NUMBER.matcher(raw).matches(), null);
                }
            }
        }
        return null;
    }

    /**
     * The text of a quoted literal, or a bare number; {@code null} for anything else. AWS evaluates
     * other unquoted values (a word, {@code 1+1}) as expressions, which this engine does not support.
     */
    private static String literal(String s) {
        if (!s.isEmpty() && (s.charAt(0) == '\'' || s.charAt(0) == '"')) {
            int close = s.indexOf(s.charAt(0), 1);
            return close == s.length() - 1 ? s.substring(1, close) : null;
        }
        return NUMBER.matcher(s).matches() ? s : null;
    }

    /**
     * Evaluate the query against the given events.
     *
     * @return ordered result rows and the count of matching events for stats queries, or returned
     *         rows after dedup and limit for nonaggregated queries. Nonaggregated rows map projected
     *         fields to values and append a synthetic {@code @ptr}; stats rows contain only aggregate
     *         and grouping fields.
     */
    Evaluation evaluate(List<LogEvent> events, int defaultLimit) {
        List<Row> rows = new ArrayList<>(events.size());
        for (LogEvent e : events) {
            rows.add(new Row(e, tryParse(e.getMessage())));
        }

        // filter (logical AND across filter stages, OR within one)
        List<Row> matched = new ArrayList<>();
        for (Row row : rows) {
            if (passesFilters(row)) {
                matched.add(row);
            }
        }

        if (stats != null) {
            return new Evaluation(evaluateStats(matched, defaultLimit), matched.size());
        }

        // sort
        if (sortField != null) {
            Comparator<Row> cmp = comparatorFor(sortField);
            matched.sort(sortDesc ? cmp.reversed() : cmp);
        } else if (dedupFields != null && !dedupFields.isEmpty()) {
            // AWS: when dedup runs without an explicit preceding sort, results are ordered by the
            // default descending @timestamp sort before duplicates are discarded, so the first
            // (newest) row per tuple is the one kept. Reuse the @timestamp comparator reversed so
            // the sequence/eventId tie-break stays consistent with an explicit `sort @timestamp desc`.
            matched.sort(comparatorFor("@timestamp").reversed());
        }

        // dedup (keep first occurrence per tuple, after sorting)
        if (dedupFields != null && !dedupFields.isEmpty()) {
            List<Row> deduped = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Row row : matched) {
                StringBuilder key = new StringBuilder();
                for (String df : dedupFields) {
                    key.append(resolve(row, df)).append('\0');
                }
                if (seen.add(key.toString())) {
                    deduped.add(row);
                }
            }
            matched = deduped;
        }

        // limit
        int max = limit != null ? Math.min(limit, defaultLimit) : defaultLimit;
        if (max >= 0 && matched.size() > max) {
            matched = matched.subList(0, max);
        }

        // project
        List<LinkedHashMap<String, String>> out = new ArrayList<>(matched.size());
        for (Row row : matched) {
            LinkedHashMap<String, String> projected = new LinkedHashMap<>();
            for (String field : fields) {
                String value = resolve(row, field);
                projected.put(field, value != null ? value : "");
            }
            projected.putIfAbsent("@ptr", row.event.getEventId());
            out.add(projected);
        }
        return new Evaluation(out, out.size());
    }

    private List<LinkedHashMap<String, String>> evaluateStats(List<Row> matched, int defaultLimit) {
        Map<List<String>, List<AggregateAccumulator>> grouped = new LinkedHashMap<>();
        for (Row row : matched) {
            List<String> key = new ArrayList<>(stats.groups().size());
            for (GroupSpec group : stats.groups()) {
                key.add(group.binMillis() > 0
                        ? TS_FORMAT.format(Instant.ofEpochMilli(
                                Math.floorDiv(row.event.getTimestamp(), group.binMillis()) * group.binMillis()))
                        : resolve(row, group.field()));
            }
            List<AggregateAccumulator> accumulators = grouped.computeIfAbsent(key, ignored -> {
                List<AggregateAccumulator> created = new ArrayList<>(stats.aggregates().size());
                for (int i = 0; i < stats.aggregates().size(); i++) {
                    created.add(new AggregateAccumulator());
                }
                return created;
            });
            for (int i = 0; i < stats.aggregates().size(); i++) {
                AggregateSpec aggregate = stats.aggregates().get(i);
                AggregateAccumulator accumulator = accumulators.get(i);
                String value = aggregate.field() == null || aggregate.field().equals("*")
                        ? null : resolve(row, aggregate.field());
                switch (aggregate.op()) {
                    case COUNT -> {
                        if (aggregate.field() == null || aggregate.field().equals("*") || value != null) {
                            accumulator.count++;
                        }
                    }
                    case COUNT_DISTINCT -> {
                        if (value != null) {
                            accumulator.distinct.add(value);
                        }
                    }
                    case LATEST -> {
                        if (value != null && row.event.getTimestamp() >= accumulator.latestTimestamp) {
                            accumulator.latest = value;
                            accumulator.latestTimestamp = row.event.getTimestamp();
                        }
                    }
                }
            }
        }
        if (grouped.isEmpty() && stats.groups().isEmpty()) {
            List<AggregateAccumulator> empty = new ArrayList<>();
            for (int i = 0; i < stats.aggregates().size(); i++) {
                empty.add(new AggregateAccumulator());
            }
            grouped.put(List.of(), empty);
        }
        List<LinkedHashMap<String, String>> out = new ArrayList<>(grouped.size());
        for (Map.Entry<List<String>, List<AggregateAccumulator>> entry : grouped.entrySet()) {
            LinkedHashMap<String, String> result = new LinkedHashMap<>();
            for (int i = 0; i < stats.aggregates().size(); i++) {
                AggregateSpec aggregate = stats.aggregates().get(i);
                AggregateAccumulator accumulator = entry.getValue().get(i);
                result.put(aggregate.name(), switch (aggregate.op()) {
                    case COUNT -> Long.toString(accumulator.count);
                    case COUNT_DISTINCT -> Integer.toString(accumulator.distinct.size());
                    case LATEST -> accumulator.latest == null ? "" : accumulator.latest;
                });
            }
            for (int i = 0; i < stats.groups().size(); i++) {
                String value = entry.getKey().get(i);
                result.put(stats.groups().get(i).name(), value == null ? "" : value);
            }
            out.add(result);
        }
        if (sortAfterStats && sortField != null) {
            boolean numeric = stats.aggregates().stream().anyMatch(aggregate ->
                    aggregate.name().equals(sortField) && aggregate.op() != AggregateOp.LATEST);
            Comparator<LinkedHashMap<String, String>> cmp = numeric
                    ? Comparator.comparing(row -> new BigDecimal(row.get(sortField)))
                    : Comparator.comparing(row -> row.getOrDefault(sortField, ""), LogsInsightsQuery::compareValues);
            out.sort(sortDesc ? cmp.reversed() : cmp);
        }
        int max = limit != null ? Math.min(limit, defaultLimit) : defaultLimit;
        if (max >= 0 && out.size() > max) {
            return new ArrayList<>(out.subList(0, max));
        }
        return out;
    }

    private static final class AggregateAccumulator {
        long count;
        final Set<String> distinct = new HashSet<>();
        String latest;
        long latestTimestamp = Long.MIN_VALUE;
    }

    private boolean passesFilters(Row row) {
        for (List<Filter> anyOf : filters) {
            if (anyOf.stream().noneMatch(f -> matches(row, f))) {
                return false;
            }
        }
        return true;
    }

    private boolean matches(Row row, Filter f) {
        String actual = resolve(row, f.field());
        return switch (f.op()) {
            case PRESENT -> actual != null;
            case EQUALS, NOT_EQUALS -> {
                boolean equal = actual != null
                        && (f.numeric() ? sameNumber(actual, f.value()) : actual.equals(f.value()));
                yield f.op() == FilterOp.EQUALS ? equal : !equal;
            }
            case LIKE, NOT_LIKE -> {
                boolean found = actual != null && (f.regex() != null
                        ? f.regex().matcher(actual).find() : actual.contains(f.value()));
                yield actual != null && (f.op() == FilterOp.LIKE ? found : !found);
            }
        };
    }

    /** A bare number compares by value on AWS, so {@code n = 2} matches 2, 2.0 and 02. */
    private static boolean sameNumber(String actual, String expected) {
        try {
            return new BigDecimal(actual).compareTo(new BigDecimal(expected)) == 0;
        } catch (NumberFormatException ignored) {
            // A non-numeric field value is simply not equal to a number.
            return false;
        }
    }

    private Comparator<Row> comparatorFor(String field) {
        if ("@timestamp".equals(field)) {
            return Comparator.<Row>comparingLong(r -> r.event.getTimestamp())
                    .thenComparingLong(r -> r.event.getSequence())
                    .thenComparing(r -> r.event.getEventId());
        }
        if ("@ingestionTime".equals(field)) {
            // ingestionTime is one wall-clock value per PutLogEvents batch, so whole batches tie on it;
            // the sequence/eventId tie-break keeps same-batch events in a stable ingestion order.
            return Comparator.<Row>comparingLong(r -> r.event.getIngestionTime())
                    .thenComparingLong(r -> r.event.getSequence())
                    .thenComparing(r -> r.event.getEventId());
        }
        return Comparator.comparing(r -> {
            String v = resolve(r, field);
            return v != null ? v : "";
        }, LogsInsightsQuery::compareValues);
    }

    // Insights sorts text before digit-only values. Compare significant digits without a size limit.
    private static int compareValues(String left, String right) {
        boolean leftNumber = DIGITS.matcher(left).matches();
        boolean rightNumber = DIGITS.matcher(right).matches();
        if (leftNumber != rightNumber) {
            return leftNumber ? 1 : -1;
        }
        if (leftNumber) {
            int leftStart = firstSignificantDigit(left);
            int rightStart = firstSignificantDigit(right);
            int length = Integer.compare(left.length() - leftStart, right.length() - rightStart);
            if (length != 0) {
                return length;
            }
            int value = left.substring(leftStart).compareTo(right.substring(rightStart));
            if (value != 0) {
                return value;
            }
            return left.compareTo(right);
        }
        return compareText(left, right);
    }

    private static int compareText(String left, String right) {
        for (int i = 0; i < left.length() && i < right.length(); i++) {
            char a = left.charAt(i);
            char b = right.charAt(i);
            // Compare lengths once per run, including leading zeros. Equal widths sort by character.
            if (isDigit(a) && isDigit(b) && (i == 0 || !isDigit(left.charAt(i - 1)))) {
                int length = Integer.compare(digitEnd(left, i), digitEnd(right, i));
                if (length != 0) {
                    return length;
                }
            }
            if (a != b) {
                return Character.compare(a, b);
            }
        }
        return Integer.compare(left.length(), right.length());
    }

    private static int digitEnd(String value, int start) {
        int end = start + 1;
        while (end < value.length() && isDigit(value.charAt(end))) {
            end++;
        }
        return end;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static int firstSignificantDigit(String value) {
        int start = 0;
        while (start < value.length() - 1 && value.charAt(start) == '0') {
            start++;
        }
        return start;
    }

    private String resolve(Row row, String field) {
        switch (field) {
            case "@timestamp":
                return TS_FORMAT.format(Instant.ofEpochMilli(row.event.getTimestamp()));
            case "@ingestionTime":
                return TS_FORMAT.format(Instant.ofEpochMilli(row.event.getIngestionTime()));
            case "@message":
                return row.event.getMessage();
            case "@ptr":
                return row.event.getEventId();
            default:
                if (row.json == null) {
                    return null;
                }
                JsonNode node = row.json;
                for (String seg : field.split("\\.")) {
                    if (node == null) {
                        return null;
                    }
                    node = node.get(seg);
                }
                if (node == null || node.isNull()) {
                    return null;
                }
                return node.isValueNode() ? JsonNodes.asText(node) : node.toString();
        }
    }

    private static JsonNode tryParse(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(message);
        } catch (Exception e) {
            return null;
        }
    }

    private static final class Row {
        final LogEvent event;
        final JsonNode json;

        Row(LogEvent event, JsonNode json) {
            this.event = event;
            this.json = json;
        }
    }
}

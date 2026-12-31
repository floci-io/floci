package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CsvParser;
import io.floci.aws.services.s3.S3SelectInterpreter.Absent;
import io.floci.aws.services.s3.S3SelectInterpreter.Record;
import io.floci.aws.services.s3.S3SelectSql.AllOf;
import io.floci.aws.services.s3.S3SelectSql.Index;
import io.floci.aws.services.s3.S3SelectSql.Item;
import io.floci.aws.services.s3.S3SelectSql.Name;
import io.floci.aws.services.s3.S3SelectSql.Step;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Runs S3 Select over a CSV or JSON object Floci reads itself, a record at a time: the statement is parsed by
 * {@link S3SelectSql}, as for floci-duck, and run by {@link S3SelectInterpreter}.
 */
class S3SelectEvaluator {

    private static final Logger LOG = Logger.getLogger(S3SelectEvaluator.class);

    // S3 Select's limit on the length of a record in the input or the result, its maxCharsPerRecord of 1 MB.
    static final int MAX_RECORD_CHARS = 1024 * 1024;
    // A JSON parser reads ahead of the element it is on; past the record limit by this much, the
    // element is too long whatever the read-ahead holds.
    private static final int PARSER_READ_AHEAD = 64 * 1024;
    // A CSV field named by its position, counted from 1; leading zeroes are allowed.
    private static final Pattern POSITION = Pattern.compile("_0*(\\d+)");

    static AwsException overMaxRecordSize() {
        return new AwsException("OverMaxRecordSize",
                "The length of a record in the input or result is greater than the maxCharsPerRecord limit of 1 MB.", 400);
    }

    /** A parsed {@code SELECT ... FROM S3Object} statement, checked before any of the object is read. */
    static final class Query {
        private final S3SelectSql.Query statement;

        private Query(S3SelectSql.Query statement) {
            this.statement = statement;
        }

        private boolean limitReached(int selected) {
            return statement.limit() != null && selected >= statement.limit();
        }
    }

    /** Where an evaluation hands each selected record, without its line break. */
    @FunctionalInterface
    interface RecordSink {
        void accept(String record) throws IOException;
    }

    /**
     * Parses {@code expression}: one outside S3 Select's grammar fails with the error S3 gives it, and one this
     * evaluator does not run with {@code NotImplemented}.
     */
    static Query parse(String expression) {
        S3SelectSql.Query statement = S3SelectSql.parse(expression);
        S3SelectInterpreter.check(statement);
        return new Query(statement);
    }

    // ── CSV evaluation ─────────────────────────────────────────────────────

    /**
     * Evaluates {@code query} over CSV read from {@code in} one line at a time, its fields separated by
     * {@code fieldDelimiter}, handing each selected record to {@code out}, and stops reading once the LIMIT is
     * reached.
     */
    static void evaluateCsv(BufferedReader reader, Query query, String fileHeaderInfo, String fieldDelimiter,
                            ObjectMapper mapper, S3SelectOutput output, RecordSink out) throws IOException {
        LineReader in = new LineReader(reader);
        List<String> headers = List.of();
        if ("USE".equalsIgnoreCase(fileHeaderInfo) || "IGNORE".equalsIgnoreCase(fileHeaderInfo)) {
            String header = in.readLine();
            if (header != null && "USE".equalsIgnoreCase(fileHeaderInfo)) {
                headers = CsvParser.parseLine(header, fieldDelimiter).stream().map(String::trim).toList();
            }
        }
        Selection selection = new Selection(query, mapper, "JSON".equalsIgnoreCase(output.format()), output, out);
        String line;
        while (!selection.done() && (line = in.readLine()) != null) {
            // A line of nothing but tabs is blank, but in a tab separated object it is a record of empty fields.
            if (!line.trim().isEmpty() || line.contains(fieldDelimiter)) {
                selection.read(new CsvRecord(CsvParser.parseLine(line, fieldDelimiter), headers));
            }
        }
        selection.finish();
    }

    /**
     * A CSV record: fields named by the header row, where there is one, and by position, {@code _1} for the first.
     * A field the record is too short to hold is null.
     */
    private record CsvRecord(List<String> row, List<String> headers) implements Record {

        @Override
        public Object at(List<Step> path) {
            if (path.isEmpty()) {
                throw S3SelectSql.notImplemented("a whole CSV record as a value");
            }
            if (path.size() > 1 || !(path.get(0) instanceof Name(var text, var quoted))) {
                return Absent.MISSING;
            }
            Matcher position = POSITION.matcher(text);
            if (position.matches()) {
                String digits = position.group(1);
                return field(digits.length() > 9 ? Integer.MAX_VALUE : Integer.parseInt(digits) - 1);
            }
            int found = -1;
            for (int i = 0; i < headers.size(); i++) {
                if (S3SelectSql.names(text, quoted, headers.get(i))) {
                    if (found >= 0) {
                        throw S3SelectSql.error("AmbiguousFieldName");
                    }
                    found = i;
                }
            }
            return found < 0 ? Absent.MISSING : field(found);
        }

        private String field(int index) {
            return index >= 0 && index < row.size() ? row.get(index) : null;
        }

        @Override
        public List<Object> values() {
            return new ArrayList<>(row);
        }

        @Override
        public Map<String, Object> fields() {
            Map<String, Object> fields = new LinkedHashMap<>();
            if (headers.isEmpty()) {
                for (int i = 0; i < row.size(); i++) {
                    fields.put("_" + (i + 1), row.get(i));
                }
            } else {
                for (int i = 0; i < headers.size(); i++) {
                    fields.put(headers.get(i), field(i));
                }
            }
            return fields;
        }
    }

    // ── Duck rows formatting ───────────────────────────────────────────────

    /**
     * Serializes rows returned by floci-duck (/query) into the requested output format, with its delimiters.
     * DuckDB already applied filtering and projection, so this is pure serialization.
     */
    static String formatDuckRows(List<Map<String, Object>> rows, S3SelectOutput output, ObjectMapper mapper) {
        boolean toJson = "JSON".equalsIgnoreCase(output.format());
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> row : rows) {
            if (toJson) {
                try {
                    sb.append(mapper.writeValueAsString(row)).append("\n");
                } catch (Exception ignored) {}
            } else {
                sb.append(row.values().stream()
                        .map(v -> v == null ? "" : output.csvField(v.toString()))
                        .collect(Collectors.joining(output.fieldDelimiter()))).append(output.recordDelimiter());
            }
        }
        return sb.toString();
    }

    // ── JSON evaluation ────────────────────────────────────────────────────

    /**
     * Evaluates {@code query} over JSON read from {@code in}, a record at a time: the elements of a
     * top-level array, or else one JSON value per line. Each selected record goes to {@code out}, and
     * reading stops once the LIMIT is reached.
     */
    static void evaluateJson(BufferedReader in, Query query, ObjectMapper mapper, S3SelectOutput output,
                             RecordSink out) throws IOException {
        Selection selection = new Selection(query, mapper, !"CSV".equalsIgnoreCase(output.format()), output, out);
        if (startsWithArray(in)) {
            ElementLimitedReader limited = new ElementLimitedReader(in);
            JsonParser parser = mapper.createParser(limited);
            try {
                parser.nextToken();
                while (!selection.done()) {
                    JsonToken token = parser.nextToken();
                    if (token == null || token == JsonToken.END_ARRAY) {
                        break;
                    }
                    limited.startElement();
                    long start = parser.currentTokenLocation().getCharOffset();
                    JsonNode row = mapper.readTree(parser);
                    limited.endElement();
                    if (parser.currentLocation().getCharOffset() - start > MAX_RECORD_CHARS) {
                        throw overMaxRecordSize();
                    }
                    selection.read(new JsonRecord(row));
                }
            } catch (JacksonException e) {
                // An element the parser gave up on past the record limit is over it, whatever stopped
                // the parser: a number, for one, it reads whole before checking its own length limit.
                if (limited.overRecordLimit()) {
                    throw overMaxRecordSize();
                }
                // The records before the malformed part have been returned; the rest cannot be read. A total
                // over the records before it would be wrong, so an aggregate statement fails instead.
                if (selection.aggregates()) {
                    throw S3SelectSql.error("JSONParsingError");
                }
                LOG.debugv("Stopped reading a malformed JSON array for S3 Select: {0}", e.getOriginalMessage());
            }
            selection.finish();
            return;
        }
        LineReader lines = new LineReader(in);
        String line;
        while (!selection.done() && (line = lines.readLine()) != null) {
            if (line.trim().isEmpty()) {
                continue;
            }
            JsonNode row;
            try {
                row = mapper.readTree(line);
            } catch (JacksonException ignored) {
                // A line that is not JSON is not a record; it is skipped, as it always has been.
                continue;
            }
            selection.read(new JsonRecord(row));
        }
        selection.finish();
    }

    /** Whether the first character after any leading whitespace opens an array; nothing is consumed. */
    private static boolean startsWithArray(BufferedReader in) throws IOException {
        while (true) {
            in.mark(1);
            int c = in.read();
            if (c < 0) {
                return false;
            }
            if (!Character.isWhitespace(c)) {
                in.reset();
                return c == '[';
            }
        }
    }

    /**
     * A JSON record: a path names its fields, in any case unless quoted, and indexes its lists from 0. A name that
     * matches more than one field is refused, as S3 refuses it.
     */
    private record JsonRecord(JsonNode row) implements Record {

        @Override
        public Object at(List<Step> path) {
            JsonNode node = row;
            for (Step step : path) {
                node = switch (step) {
                    case Name(var text, var quoted) -> field(node, text, quoted);
                    case Index(var index) -> node.isArray() ? node.get((int) index) : null;
                };
                if (node == null) {
                    return Absent.MISSING;
                }
            }
            return S3SelectInterpreter.fromJson(node);
        }

        private static JsonNode field(JsonNode node, String name, boolean quoted) {
            if (!node.isObject()) {
                return null;
            }
            if (quoted) {
                return node.get(name);
            }
            JsonNode found = null;
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                if (S3SelectSql.names(name, false, field.getKey())) {
                    if (found != null) {
                        throw S3SelectSql.error("AmbiguousFieldName");
                    }
                    found = field.getValue();
                }
            }
            return found;
        }

        @Override
        public List<Object> values() {
            List<Object> values = new ArrayList<>();
            if (row.isObject()) {
                for (Map.Entry<String, JsonNode> field : row.properties()) {
                    values.add(S3SelectInterpreter.fromJson(field.getValue()));
                }
            } else {
                values.add(S3SelectInterpreter.fromJson(row));
            }
            return values;
        }

        @Override
        public Map<String, Object> fields() {
            Map<String, Object> fields = new LinkedHashMap<>();
            if (row.isObject()) {
                for (Map.Entry<String, JsonNode> field : row.properties()) {
                    fields.put(field.getKey(), S3SelectInterpreter.fromJson(field.getValue()));
                }
            } else {
                fields.put("_1", S3SelectInterpreter.fromJson(row));
            }
            return fields;
        }
    }

    // ── Selection ──────────────────────────────────────────────────────────

    /**
     * What a query does with each record read: a record the WHERE clause selects is written as the SELECT list
     * makes it, until the LIMIT is reached, or, for an aggregate statement, counted towards the one record
     * written once the object is read.
     */
    private static final class Selection {

        private final Query query;
        private final S3SelectInterpreter interpreter;
        private final ObjectMapper mapper;
        private final boolean toJson;
        private final S3SelectOutput output;
        private final RecordSink out;
        private int selected;

        Selection(Query query, ObjectMapper mapper, boolean toJson, S3SelectOutput output, RecordSink out) {
            this.query = query;
            this.interpreter = new S3SelectInterpreter(query.statement);
            this.mapper = mapper;
            this.toJson = toJson;
            this.output = output;
            this.out = out;
        }

        boolean aggregates() {
            return interpreter.aggregates();
        }

        /** Whether no further record can change the result. */
        boolean done() {
            return query.limitReached(interpreter.aggregates() ? 0 : selected);
        }

        void read(Record record) throws IOException {
            if (!interpreter.selects(record)) {
                return;
            }
            if (interpreter.aggregates()) {
                interpreter.accumulate(record);
                return;
            }
            out.accept(write(record));
            selected++;
        }

        void finish() throws IOException {
            if (interpreter.aggregates() && !query.limitReached(0)) {
                out.accept(write(S3SelectInterpreter.NO_RECORD));
            }
        }

        /**
         * The record the SELECT list makes of {@code record}, refused as soon as it is past the record limit: a
         * list can name one long field many times, and the record is never built whole to be measured.
         */
        private String write(Record record) {
            List<Item> items = query.statement.items();
            if (toJson) {
                if (items == null && record instanceof JsonRecord(JsonNode row)) {
                    return mapper.writeValueAsString(row);
                }
                JsonRecordWriter json = new JsonRecordWriter(mapper.createObjectNode());
                if (items == null) {
                    record.fields().forEach(json::put);
                }
                for (int i = 0; items != null && i < items.size(); i++) {
                    Item item = items.get(i);
                    if (item.expr() instanceof AllOf) {
                        record.fields().forEach(json::put);
                    } else {
                        json.put(S3SelectSql.columnName(query.statement.alias(), item, i + 1),
                                interpreter.evaluate(item.expr(), record));
                    }
                }
                return json.write(mapper);
            }
            CsvRecordWriter csv = new CsvRecordWriter(output);
            if (items == null) {
                record.values().forEach(csv::add);
            }
            for (int i = 0; items != null && i < items.size(); i++) {
                Item item = items.get(i);
                if (item.expr() instanceof AllOf) {
                    record.values().forEach(csv::add);
                } else {
                    csv.add(interpreter.evaluate(item.expr(), record));
                }
            }
            return csv.toString();
        }
    }

    /** A CSV record, refused once its fields are past the record limit. */
    private static final class CsvRecordWriter {

        private final S3SelectOutput output;
        private final StringBuilder line = new StringBuilder();
        private boolean empty = true;

        CsvRecordWriter(S3SelectOutput output) {
            this.output = output;
        }

        void add(Object value) {
            String field = output.csvField(S3SelectInterpreter.text(value));
            if (line.length() + field.length() + (empty ? 0 : output.fieldDelimiter().length()) > MAX_RECORD_CHARS) {
                throw overMaxRecordSize();
            }
            if (!empty) {
                line.append(output.fieldDelimiter());
            }
            line.append(field);
            empty = false;
        }

        @Override
        public String toString() {
            return line.toString();
        }
    }

    /**
     * A JSON record, refused once the text put in it is past the record limit, and again if its JSON is: a value
     * taken from the input is shared rather than copied, so only its JSON shows its length.
     */
    private static final class JsonRecordWriter {

        private final ObjectNode json;
        private long length;

        JsonRecordWriter(ObjectNode json) {
            this.json = json;
        }

        String write(ObjectMapper mapper) {
            LimitedWriter out = new LimitedWriter();
            mapper.writeValue(out, json);
            return out.toString();
        }

        // A missing value is left out of a JSON record.
        void put(String name, Object value) {
            length += name.length() + (value instanceof String text ? text.length() : 0);
            if (length > MAX_RECORD_CHARS) {
                throw overMaxRecordSize();
            }
            switch (value) {
                case null -> json.putNull(name);
                case Absent absent -> {
                    // Left out.
                }
                case String text -> json.put(name, text);
                case Boolean truth -> json.put(name, truth);
                case Long integer -> json.put(name, integer);
                case BigDecimal decimal -> json.put(name, decimal);
                case Double number -> json.put(name, number);
                case JsonNode node -> json.set(name, node);
                default -> json.put(name, value.toString());
            }
        }
    }

    // ── Bounded reading ────────────────────────────────────────────────────

    /**
     * Reads the lines of an object, split at {@code \n} with a {@code \r} before it dropped, the way
     * the object has always been split, and fails a line longer than the record limit before holding
     * more of it.
     */
    private static final class LineReader {

        private final Reader in;
        private final char[] buffer = new char[8192];
        private int position;
        private int limit;

        LineReader(Reader in) {
            this.in = in;
        }

        /** The next line, or {@code null} at the end of the object. */
        String readLine() throws IOException {
            StringBuilder line = null;
            while (true) {
                if (position == limit) {
                    int read = in.read(buffer, 0, buffer.length);
                    if (read < 0) {
                        if (line != null && line.length() > MAX_RECORD_CHARS) {
                            throw overMaxRecordSize();
                        }
                        return line == null ? null : line.toString();
                    }
                    position = 0;
                    limit = read;
                }
                int start = position;
                while (position < limit && buffer[position] != '\n') {
                    position++;
                }
                if (line == null) {
                    line = new StringBuilder();
                }
                line.append(buffer, start, position - start);
                // One character over the limit can still be the \r of a \r\n.
                if (line.length() > MAX_RECORD_CHARS + 1) {
                    throw overMaxRecordSize();
                }
                if (position < limit) {
                    position++;
                    int length = line.length();
                    if (length > 0 && line.charAt(length - 1) == '\r') {
                        line.setLength(length - 1);
                    }
                    if (line.length() > MAX_RECORD_CHARS) {
                        throw overMaxRecordSize();
                    }
                    return line.toString();
                }
            }
        }
    }

    /**
     * Counts what a JSON parser reads towards the array element it is on, so an element cannot grow
     * past the record limit, by more than the parser's read-ahead, before it is rejected. Everything
     * read inside an element counts. Between elements only what is not whitespace counts: whitespace
     * there is skipped without being held, while anything else is the next element, which a parser
     * can read whole before it is handed over, as it does a number.
     */
    private static final class ElementLimitedReader extends FilterReader {

        private boolean inElement;
        private long counted;

        ElementLimitedReader(Reader in) {
            super(in);
        }

        void startElement() {
            inElement = true;
        }

        void endElement() {
            inElement = false;
            counted = 0;
        }

        boolean overRecordLimit() {
            return counted > MAX_RECORD_CHARS;
        }

        @Override
        public int read() throws IOException {
            int c = super.read();
            if (c >= 0) {
                count((char) c);
            }
            return c;
        }

        @Override
        public int read(char[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            for (int i = offset; i < offset + read; i++) {
                count(buffer[i]);
            }
            return read;
        }

        private void count(char c) {
            if (inElement || !Character.isWhitespace(c)) {
                counted++;
                if (counted > MAX_RECORD_CHARS + PARSER_READ_AHEAD) {
                    throw overMaxRecordSize();
                }
            }
        }
    }

    /** Text written up to the record limit; writing past it is refused. */
    private static final class LimitedWriter extends Writer {

        private final StringBuilder text = new StringBuilder();

        @Override
        public void write(char[] buffer, int offset, int length) {
            if (text.length() + length > MAX_RECORD_CHARS) {
                throw overMaxRecordSize();
            }
            text.append(buffer, offset, length);
        }

        @Override
        public void flush() {
            // Nothing is buffered.
        }

        @Override
        public void close() {
            // Nothing to release.
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }
}

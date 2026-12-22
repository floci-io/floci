package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.athena.TrinoSqlCompatibility.Span;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A {@code CREATE TABLE [IF NOT EXISTS] table [WITH (property = value, ...)] AS query [WITH [NO] DATA]}.
 *
 * @param database the database the name gives, null when it leaves it to the query context
 * @param query    the query's own text, in Athena SQL
 * @param data     whether the table takes the query's rows, or only its columns ({@code WITH NO DATA})
 */
record AthenaCreateTableAs(String database, String table, boolean ifNotExists, Properties properties, String query,
                           boolean data) {

    private static final String DEFAULT_CATALOG = "awsdatacatalog";
    private static final String DEFAULT_FIELD_DELIMITER = "\u0001";
    private static final Set<String> COMPRESSION_PROPERTIES = Set.of("write_compression", "parquet_compression",
            "orc_compression");
    private static final Set<String> TEXT_COMPRESSIONS = Set.of("GZIP", "ZSTD", "NONE");
    private static final Set<String> PARQUET_COMPRESSIONS = Set.of("GZIP", "SNAPPY", "ZSTD", "LZ4", "NONE");
    private static final int MAX_ZSTD_LEVEL = 22;

    enum Format { PARQUET, JSON, TEXTFILE }

    /**
     * The table properties.
     *
     * @param location         {@code external_location}, null when the statement gives none
     * @param compressionLevel null when the statement gives none
     */
    record Properties(Format format, String location, String compression, Integer compressionLevel,
                      String fieldDelimiter, List<String> partitionedBy) {
    }

    /**
     * The statement {@code sql} holds, or null when it is no {@code CREATE TABLE AS} or creates a table in an S3
     * Tables catalog, the query's {@code contextCatalog} unless its name gives another.
     */
    static AthenaCreateTableAs parse(String sql, String contextCatalog) {
        if (!AthenaHiveDdl.isCreateTableAs(sql)) {
            return null;
        }
        return new Parser(sql).statement(contextCatalog);
    }

    static AwsException invalid(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }

    private static final class Parser {
        private final String sql;
        private final List<Span> tokens;
        private int position;

        private Parser(String sql) {
            this.sql = sql;
            this.tokens = TrinoSqlCompatibility.tokens(sql, sql.length());
        }

        private AthenaCreateTableAs statement(String contextCatalog) {
            expect("CREATE");
            expect("TABLE");
            boolean ifNotExists = accept("IF");
            if (ifNotExists) {
                expect("NOT");
                expect("EXISTS");
            }
            List<String> name = new ArrayList<>(List.of(name()));
            while (accept(".")) {
                name.add(name());
            }
            if (name.size() > 3) {
                throw invalid("Too many parts in table name: " + String.join(".", name));
            }
            String catalog = name.size() == 3 ? name.getFirst() : contextCatalog;
            if (AthenaIcebergStatements.s3TablesBucket(catalog) != null) {
                return null;
            }
            if (name.size() == 3 && !catalog.equals(DEFAULT_CATALOG)) {
                throw invalid("CREATE TABLE AS creates a table in the catalog " + DEFAULT_CATALOG + ", not in '"
                        + catalog + "'");
            }
            Properties properties = properties(accept("WITH") ? values() : Map.of());
            expect("AS");
            if (position == tokens.size()) {
                throw invalid("CREATE TABLE AS is missing its query");
            }
            int start = tokens.get(position).start();
            int last = is(tokens.size() - 1, ";") ? tokens.size() - 1 : tokens.size();
            boolean data = true;
            if (is(last - 1, "DATA") && is(last - 2, "WITH")) {
                last -= 2;
            } else if (is(last - 1, "DATA") && is(last - 2, "NO") && is(last - 3, "WITH")) {
                last -= 3;
                data = false;
            }
            if (last <= position) {
                throw invalid("CREATE TABLE AS is missing its query");
            }
            return new AthenaCreateTableAs(name.size() == 1 ? null : name.get(name.size() - 2), name.getLast(),
                    ifNotExists, properties, sql.substring(start, tokens.get(last - 1).end()), data);
        }

        /** The {@code (name = value, ...)} list: a string, number or boolean as text, an {@code ARRAY} as a list. */
        private Map<String, Object> values() {
            expect("(");
            Map<String, Object> values = new LinkedHashMap<>();
            do {
                String property = text(next());
                expect("=");
                if (values.put(property, value()) != null) {
                    throw invalid("Duplicate property: " + property);
                }
            } while (accept(","));
            expect(")");
            return values;
        }

        private Object value() {
            if (!accept("ARRAY")) {
                return scalar();
            }
            expect("[");
            List<String> values = new ArrayList<>();
            if (!accept("]")) {
                do {
                    values.add(scalar());
                } while (accept(","));
                expect("]");
            }
            return values;
        }

        private String scalar() {
            String text = text(next());
            if (text.startsWith("'")) {
                return text.substring(1, text.length() - 1).replace("''", "'");
            }
            if (Character.isLetterOrDigit(text.charAt(0))) {
                return text;
            }
            throw invalid("Expected a property value but found '" + text + "'");
        }

        private String name() {
            Span token = next();
            if (!TrinoSqlCompatibility.isName(sql, token)) {
                throw invalid("Expected a table name but found '" + text(token) + "'");
            }
            String text = text(token);
            if (text.startsWith("`")) {
                throw invalid("backquoted identifiers are not supported; use double quotes to quote identifiers");
            }
            return (text.startsWith("\"") ? text.substring(1, text.length() - 1).replace("\"\"", "\"") : text)
                    .toLowerCase(Locale.ROOT);
        }

        private Span next() {
            if (position == tokens.size()) {
                throw invalid("The statement ends early");
            }
            return tokens.get(position++);
        }

        private String text(Span token) {
            return sql.substring(token.start(), token.end());
        }

        private boolean is(int index, String text) {
            return index >= 0 && index < tokens.size() && text.equalsIgnoreCase(text(tokens.get(index)));
        }

        private boolean accept(String text) {
            if (is(position, text)) {
                position++;
                return true;
            }
            return false;
        }

        private void expect(String text) {
            if (!accept(text)) {
                throw invalid("Expected '" + text + "'" + (position < tokens.size()
                        ? " but found '" + text(tokens.get(position)) + "'" : " at the end"));
            }
        }
    }

    /**
     * The properties of a Hive table, checked. One Athena takes and Floci does not run is refused rather than ignored,
     * so no table differs from what its statement asks for.
     */
    private static Properties properties(Map<String, Object> values) {
        // First, since an Iceberg table takes properties of its own.
        String tableType = string(values, "table_type", "HIVE").toUpperCase(Locale.ROOT);
        if (tableType.equals("ICEBERG")) {
            throw invalid("CREATE TABLE AS with table_type = 'ICEBERG' is not supported yet");
        }
        if (!tableType.equals("HIVE")) {
            throw invalidProperty("table_type", tableType);
        }
        Format format = Format.PARQUET;
        String compression = null;
        for (String property : values.keySet()) {
            switch (property) {
                case "table_type", "compression_level", "field_delimiter", "partitioned_by" -> { }
                case "is_external" -> {
                    if (!"true".equalsIgnoreCase(string(values, property, null))) {
                        throw invalid("is_external = false is supported only for an Iceberg table");
                    }
                }
                case "external_location" -> {
                    String location = string(values, property, null);
                    if (TableLocation.of(location) == null || TableLocation.of(location).bucket().isEmpty()) {
                        throw invalidProperty(property, location);
                    }
                }
                case "format" -> format = format(string(values, property, null));
                case "write_compression", "parquet_compression", "orc_compression" -> {
                    if (compression != null) {
                        throw invalid("Only one of the properties " + COMPRESSION_PROPERTIES.stream().sorted().toList()
                                + " can be specified");
                    }
                    compression = string(values, property, null).toUpperCase(Locale.ROOT);
                }
                case "bucketed_by", "bucket_count" ->
                        throw invalid("CREATE TABLE AS with " + property + " is not supported yet");
                default -> throw invalid("INVALID_TABLE_PROPERTY: Catalog 'awsdatacatalog' table property '" + property
                        + "' does not exist");
            }
        }
        if (values.containsKey("orc_compression") || values.containsKey("parquet_compression")
                && format != Format.PARQUET) {
            throw invalid("The compression property does not apply to format " + format);
        }
        if (compression == null) {
            compression = "GZIP";
        } else if (compression.equals("UNCOMPRESSED")) {
            compression = "NONE";
        }
        if (!(format == Format.PARQUET ? PARQUET_COMPRESSIONS : TEXT_COMPRESSIONS).contains(compression)) {
            throw invalid("CREATE TABLE AS does not support " + compression + " compression for format " + format);
        }
        String delimiter = string(values, "field_delimiter", DEFAULT_FIELD_DELIMITER);
        if (delimiter.equals("\\t")) {
            // Athena takes the escape for a tab here, though a string literal of its SQL has no escapes.
            delimiter = "\t";
        }
        if (values.containsKey("field_delimiter") && (format != Format.TEXTFILE || delimiter.length() != 1)) {
            throw invalidProperty("field_delimiter", delimiter);
        }
        return new Properties(format, string(values, "external_location", null), compression,
                compressionLevel(values, compression), delimiter, partitionedBy(values));
    }

    private static Format format(String name) {
        String format = name.toUpperCase(Locale.ROOT);
        return switch (format) {
            case "PARQUET", "JSON", "TEXTFILE" -> Format.valueOf(format);
            case "ORC", "AVRO", "ION" -> throw invalid("CREATE TABLE AS with format " + format
                    + " is not supported yet; use PARQUET, JSON or TEXTFILE");
            default -> throw invalidProperty("format", name);
        };
    }

    private static Integer compressionLevel(Map<String, Object> values, String compression) {
        String level = string(values, "compression_level", null);
        if (level == null) {
            return null;
        }
        if (!compression.equals("ZSTD") || !level.matches("\\d{1,2}") || Integer.parseInt(level) < 1
                || Integer.parseInt(level) > MAX_ZSTD_LEVEL) {
            throw invalidProperty("compression_level", level);
        }
        return Integer.valueOf(level);
    }

    private static List<String> partitionedBy(Map<String, Object> values) {
        Object columns = values.getOrDefault("partitioned_by", List.of());
        if (!(columns instanceof List<?> names)) {
            throw invalidProperty("partitioned_by", columns);
        }
        return names.stream().map(name -> name.toString().toLowerCase(Locale.ROOT)).toList();
    }

    private static String string(Map<String, Object> values, String property, String otherwise) {
        Object value = values.getOrDefault(property, otherwise);
        if (value instanceof List<?>) {
            throw invalidProperty(property, value);
        }
        return (String) value;
    }

    private static AwsException invalidProperty(String property, Object value) {
        return invalid("INVALID_TABLE_PROPERTY: Invalid value for table property '" + property + "': " + value);
    }
}

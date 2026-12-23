package io.floci.aws.services.athena;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The Hive type a table Athena creates from a query declares for a column, from the type DuckDB describes it with. */
final class AthenaHiveTypes {

    private static final Pattern LIST = Pattern.compile("(.*)\\[\\d*]", Pattern.DOTALL);
    private static final Pattern FIELD = Pattern.compile("(\"(?:[^\"]|\"\")*\"|\\S+)\\s+(.+)", Pattern.DOTALL);

    /** A field name that does not break the Hive type it stands in, {@code struct<name:type,...>}. */
    private static final Pattern FIELD_NAME = Pattern.compile("[^,:<>()`]+");

    private AthenaHiveTypes() {
    }

    /** The Hive type of {@code duckType}, as Glue stores it; fails for one a Hive table cannot hold, as Athena does. */
    static String of(String duckType) {
        String type = duckType.trim();
        Matcher list = LIST.matcher(type);
        if (list.matches()) {
            return "array<" + of(list.group(1)) + ">";
        }
        String upper = type.toUpperCase(Locale.ROOT);
        if (upper.startsWith("STRUCT(")) {
            List<String> fields = new ArrayList<>();
            for (String field : parts(type)) {
                Matcher named = FIELD.matcher(field.trim());
                if (!named.matches()) {
                    throw unsupported("row");
                }
                String name = named.group(1);
                name = name.startsWith("\"") ? name.substring(1, name.length() - 1).replace("\"\"", "\"") : name;
                if (!FIELD_NAME.matcher(name).matches()) {
                    throw AthenaCreateTableAs.invalid("NOT_SUPPORTED: A table cannot hold the row field name '" + name
                            + "'");
                }
                fields.add(name.toLowerCase(Locale.ROOT) + ":" + of(named.group(2)));
            }
            return "struct<" + String.join(",", fields) + ">";
        }
        if (upper.startsWith("MAP(")) {
            List<String> parts = parts(type);
            return "map<" + of(parts.get(0)) + "," + of(parts.get(1)) + ">";
        }
        if (upper.startsWith("DECIMAL(")) {
            return upper.toLowerCase(Locale.ROOT).replace(" ", "");
        }
        if (upper.startsWith("ENUM(")) {
            return "string";
        }
        return switch (upper) {
            case "VARCHAR" -> "string";
            case "INTEGER" -> "int";
            case "TINYINT", "SMALLINT", "BIGINT", "DOUBLE", "FLOAT", "BOOLEAN", "DATE" ->
                    upper.toLowerCase(Locale.ROOT);
            // DuckDB widens sums and counts past the BIGINT that Trino gives them.
            case "HUGEINT", "UBIGINT", "UINTEGER", "USMALLINT", "UTINYINT" -> "bigint";
            case "TIMESTAMP", "TIMESTAMP_S", "TIMESTAMP_MS", "TIMESTAMP_NS" -> "timestamp";
            case "BLOB" -> "binary";
            case "TIMESTAMP WITH TIME ZONE" -> throw unsupported("timestamp(3) with time zone");
            case "\"NULL\"", "NULL" -> throw unsupported("unknown");
            default -> throw unsupported(ZonedTimestampTypes.zoneOf(type) != null
                    ? "timestamp(3) with time zone" : type.toLowerCase(Locale.ROOT));
        };
    }

    private static RuntimeException unsupported(String type) {
        return AthenaCreateTableAs.invalid("NOT_SUPPORTED: Unsupported Hive type: " + type);
    }

    /** The comma-separated parts between the parentheses {@code type} ends with. */
    private static List<String> parts(String type) {
        List<String> parts = new ArrayList<>();
        int start = type.indexOf('(') + 1;
        int depth = 0;
        boolean quoted = false;
        for (int i = start; i < type.length() - 1; i++) {
            char c = type.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == '(') {
                depth++;
            } else if (!quoted && c == ')') {
                depth--;
            } else if (!quoted && c == ',' && depth == 0) {
                parts.add(type.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(type.substring(start, type.length() - 1));
        return parts;
    }
}

package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.PostgresWire;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps PostgreSQL column types to Amazon Redshift types per the Redshift Federated Query type mapping.
 * Types that Redshift has no native federated scalar for (JSON/JSONB, UUID, INTERVAL, TIME/TIMETZ,
 * network/MAC addresses, arrays, enums, ranges, composites, and unbounded NUMERIC) are read as text and
 * materialized as {@code VARCHAR(65535)}.
 */
final class FederatedPostgresTypes {
    static final int MAX_VARCHAR_BYTES = 65535;
    static final int MAX_CHAR_BYTES = 4096;
    private static final int MAX_DECIMAL_PRECISION = 38;
    private static final Pattern NUMERIC_PRECISION = Pattern.compile("^numeric\\((\\d+),(-?\\d+)\\)$");
    private static final Pattern CHAR_LENGTH = Pattern.compile("^character\\((\\d+)\\)$");
    private static final Pattern VARCHAR_LENGTH = Pattern.compile("^character varying\\((\\d+)\\)$");

    private FederatedPostgresTypes() {
    }

    record SourceColumn(String name, String typeName, String typeType, String category,
                        String formattedType, boolean nullable) { }

    record MappedColumn(String name, String redshiftType, boolean readAsText, boolean nullable) {
        String selectExpression() {
            String quoted = PostgresWire.quoteIdentifier(name);
            return readAsText ? quoted + "::text" : quoted;
        }

        String columnDefinition() {
            return PostgresWire.quoteIdentifier(name) + " " + redshiftType;
        }
    }

    static MappedColumn map(SourceColumn column) {
        if ("A".equals(column.category()) || !"b".equals(column.typeType())) {
            return textColumn(column);
        }
        String typeName = column.typeName() == null ? "" : column.typeName().toLowerCase(Locale.ROOT);
        return switch (typeName) {
            case "int2" -> nativeColumn(column, "SMALLINT");
            case "int4" -> nativeColumn(column, "INTEGER");
            case "int8" -> nativeColumn(column, "BIGINT");
            case "bool" -> nativeColumn(column, "BOOLEAN");
            case "float4" -> nativeColumn(column, "REAL");
            case "float8" -> nativeColumn(column, "DOUBLE PRECISION");
            case "date" -> textColumn(column, "DATE");
            case "timestamp" -> textColumn(column, "TIMESTAMP");
            case "timestamptz" -> textColumn(column, "TIMESTAMPTZ");
            case "bytea" -> nativeColumn(column, "pg_catalog.varbyte");
            case "numeric" -> mapNumeric(column);
            case "bpchar" -> mapBpchar(column);
            case "varchar" -> mapVarchar(column);
            default -> textColumn(column);
        };
    }

    private static MappedColumn mapNumeric(SourceColumn column) {
        if (column.formattedType() != null) {
            Matcher matcher = NUMERIC_PRECISION.matcher(column.formattedType());
            if (matcher.matches()) {
                int precision = Integer.parseInt(matcher.group(1));
                int scale = Integer.parseInt(matcher.group(2));
                if (precision >= 1 && precision <= MAX_DECIMAL_PRECISION && scale >= 0 && scale <= precision) {
                    return nativeColumn(column, "DECIMAL(" + precision + "," + scale + ")");
                }
            }
        }
        return textColumn(column);
    }

    private static MappedColumn mapBpchar(SourceColumn column) {
        if (column.formattedType() != null) {
            Matcher matcher = CHAR_LENGTH.matcher(column.formattedType());
            if (matcher.matches()) {
                int length = Integer.parseInt(matcher.group(1));
                if (length >= 1 && length <= MAX_CHAR_BYTES) {
                    return nativeColumn(column, "CHAR(" + length + ")");
                }
                if (length > MAX_CHAR_BYTES && length <= MAX_VARCHAR_BYTES) {
                    return new MappedColumn(column.name(), "VARCHAR(" + length + ")", true, column.nullable());
                }
            }
        }
        return textColumn(column);
    }

    private static MappedColumn mapVarchar(SourceColumn column) {
        if (column.formattedType() != null) {
            Matcher matcher = VARCHAR_LENGTH.matcher(column.formattedType());
            if (matcher.matches()) {
                int length = Integer.parseInt(matcher.group(1));
                if (length >= 1 && length <= MAX_VARCHAR_BYTES) {
                    return nativeColumn(column, "VARCHAR(" + length + ")");
                }
            }
        }
        return textColumn(column);
    }

    private static MappedColumn nativeColumn(SourceColumn column, String redshiftType) {
        return new MappedColumn(column.name(), redshiftType, false, column.nullable());
    }

    private static MappedColumn textColumn(SourceColumn column) {
        return textColumn(column, "VARCHAR(" + MAX_VARCHAR_BYTES + ")");
    }

    private static MappedColumn textColumn(SourceColumn column, String redshiftType) {
        return new MappedColumn(column.name(), redshiftType, true, column.nullable());
    }
}

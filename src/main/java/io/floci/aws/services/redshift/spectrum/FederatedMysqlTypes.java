package io.floci.aws.services.redshift.spectrum;

import java.util.Locale;

/**
 * Maps RDS MySQL and Aurora MySQL column types to Amazon Redshift types per the Redshift Federated Query type
 * mapping. {@code TINYINT(1)} is a {@code BOOLEAN}, unsigned integers widen to the next signed type
 * ({@code BIGINT UNSIGNED} to {@code DECIMAL(20,0)}), {@code YEAR} is a {@code VARCHAR(4)}, and BIT, binary,
 * BLOB, TEXT, ENUM, SET and spatial types, with JSON and any type the mapping does not list, are read as text
 * into {@code VARCHAR(65535)}. Binary values are read as hexadecimal, BIT(n) values as n binary digits, and spatial
 * values as WKT. A zero {@code DATE}, {@code DATETIME} or {@code TIMESTAMP} is read as NULL.
 */
final class FederatedMysqlTypes {
    private static final int MAX_DECIMAL_PRECISION = 38;

    private FederatedMysqlTypes() {
    }

    /**
     * A column as {@code information_schema.COLUMNS} describes it. {@code characterLength} counts characters and
     * {@code octetLength} bytes in the column's character set; they and {@code numericPrecision} and
     * {@code numericScale} are null where the type has none.
     */
    record SourceColumn(String name, String dataType, String columnType, Long characterLength, Long octetLength,
                        Long numericPrecision, Long numericScale, boolean nullable) { }

    static FederatedColumn map(SourceColumn column) {
        String dataType = lower(column.dataType());
        String columnType = lower(column.columnType());
        boolean unsigned = columnType.contains("unsigned");
        return switch (dataType) {
            case "tinyint" -> columnType.startsWith("tinyint(1)")
                    ? new FederatedColumn(column.name(), "BOOLEAN", "(" + quote(column.name()) + " <> 0)", false,
                            column.nullable())
                    : nativeColumn(column, "SMALLINT");
            case "smallint" -> nativeColumn(column, unsigned ? "INTEGER" : "SMALLINT");
            case "mediumint" -> nativeColumn(column, "INTEGER");
            case "int", "integer" -> nativeColumn(column, unsigned ? "BIGINT" : "INTEGER");
            case "bigint" -> nativeColumn(column, unsigned ? "DECIMAL(20,0)" : "BIGINT");
            case "decimal", "numeric" -> mapDecimal(column);
            case "float" -> nativeColumn(column, "REAL");
            case "double", "real" -> nativeColumn(column, "DOUBLE PRECISION");
            case "char" -> mapLength(column, "CHAR", FederatedPostgresTypes.MAX_CHAR_BYTES);
            case "varchar" -> mapLength(column, "VARCHAR", FederatedPostgresTypes.MAX_VARCHAR_BYTES);
            case "date" -> zeroDateColumn(column, "DATE");
            case "datetime", "timestamp" -> zeroDateColumn(column, "TIMESTAMP");
            case "time" -> castColumn(column, "TIME");
            case "year" -> castColumn(column, "VARCHAR(4)");
            case "bit" -> textColumn(column,
                    "LPAD(BIN(" + quote(column.name()) + "), " + bitWidth(column) + ", '0')");
            case "binary", "varbinary", "tinyblob", "blob", "mediumblob", "longblob" ->
                    textColumn(column, "HEX(" + quote(column.name()) + ")");
            case "geometry", "point", "linestring", "polygon", "multipoint", "multilinestring", "multipolygon",
                 "geometrycollection", "geomcollection" ->
                    textColumn(column, "ST_AsText(" + quote(column.name()) + ")");
            default -> castColumn(column, "VARCHAR(" + FederatedPostgresTypes.MAX_VARCHAR_BYTES + ")");
        };
    }

    /**
     * Whether a MySQL {@code TIME} value, as MySQL prints it, lies in the range Redshift accepts:
     * {@code 00:00:00} to {@code 24:00:00}. MySQL allows {@code -838:59:59} to {@code 838:59:59}.
     */
    static boolean timeInRange(String text) {
        if (text.startsWith("-")) {
            return false;
        }
        int colon = text.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        int hours;
        try {
            hours = Integer.parseInt(text.substring(0, colon));
        } catch (NumberFormatException exception) {
            return false;
        }
        if (hours < 24) {
            return true;
        }
        if (hours > 24) {
            return false;
        }
        for (int i = colon; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch != ':' && ch != '.' && ch != '0') {
                return false;
            }
        }
        return true;
    }

    /** Quotes a MySQL identifier with backticks, doubling any backtick inside it. */
    static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    /** The {@code n} of {@code BIT(n)}, which {@code information_schema} reports as the numeric precision. */
    private static long bitWidth(SourceColumn column) {
        Long precision = column.numericPrecision();
        return precision != null && precision >= 1 ? precision : 1;
    }

    private static FederatedColumn mapDecimal(SourceColumn column) {
        Long precision = column.numericPrecision();
        Long scale = column.numericScale();
        if (precision != null && scale != null && precision >= 1 && precision <= MAX_DECIMAL_PRECISION
                && scale >= 0 && scale <= precision) {
            return nativeColumn(column, "DECIMAL(" + precision + "," + scale + ")");
        }
        return castColumn(column, "VARCHAR(" + FederatedPostgresTypes.MAX_VARCHAR_BYTES + ")");
    }

    /**
     * A Redshift {@code CHAR(n)} or {@code VARCHAR(n)} counts bytes and MySQL counts characters, so the width
     * is the column's byte length in its character set ({@code CHAR(10)} in utf8mb4 holds up to 40 bytes).
     */
    private static FederatedColumn mapLength(SourceColumn column, String redshiftType, int maxLength) {
        Long length = column.octetLength() != null ? column.octetLength() : column.characterLength();
        if (length != null && length >= 1 && length <= maxLength) {
            return castColumn(column, redshiftType + "(" + length + ")");
        }
        return castColumn(column, "VARCHAR(" + FederatedPostgresTypes.MAX_VARCHAR_BYTES + ")");
    }

    private static FederatedColumn zeroDateColumn(SourceColumn column, String redshiftType) {
        String text = "CAST(" + quote(column.name()) + " AS CHAR)";
        return new FederatedColumn(column.name(), redshiftType,
                "CASE WHEN " + text + " LIKE '0000-00-00%' THEN NULL ELSE " + text + " END", true,
                column.nullable());
    }

    private static FederatedColumn nativeColumn(SourceColumn column, String redshiftType) {
        return new FederatedColumn(column.name(), redshiftType, quote(column.name()), false, column.nullable());
    }

    private static FederatedColumn castColumn(SourceColumn column, String redshiftType) {
        return new FederatedColumn(column.name(), redshiftType, "CAST(" + quote(column.name()) + " AS CHAR)", true,
                column.nullable());
    }

    private static FederatedColumn textColumn(SourceColumn column, String selectExpression) {
        return new FederatedColumn(column.name(), "VARCHAR(" + FederatedPostgresTypes.MAX_VARCHAR_BYTES + ")",
                selectExpression, true, column.nullable());
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}

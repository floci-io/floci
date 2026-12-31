package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;

import java.util.Locale;
import java.util.Set;

/**
 * Maps a MySQL or MariaDB column type to the DMS data type, per "Source data types for MySQL" in the DMS User Guide.
 * The type is given as {@code information_schema.COLUMNS} reports it: {@code DATA_TYPE}, {@code COLUMN_TYPE} for the
 * {@code unsigned} attribute, and the declared length, precision and scale.
 */
public final class MySqlSourceTypes {

    /** The length DMS streams a type the guide does not list with, as for a PostgreSQL source. */
    static final int UNKNOWN_TYPE_LENGTH = 8000;
    /** The largest precision a DMS {@code NUMERIC} holds; a wider MySQL decimal, up to 65 digits, is a string. */
    static final int MAX_NUMERIC_PRECISION = 38;
    /**
     * The widest {@code TIME} value as text: a sign, three hour digits, minutes, seconds and six fractional digits,
     * as in {@code -838:59:59.000000}. The guide maps {@code TIME} to a {@code STRING} without giving a length.
     */
    static final int TIME_TEXT_LENGTH = 17;
    private static final int TINY_LENGTH = 255;
    private static final int BLOB_LENGTH = 65_535;
    private static final Set<String> SPATIAL_TYPES = Set.of("geometry", "point", "linestring", "polygon",
            "multipoint", "multilinestring", "multipolygon", "geometrycollection", "geomcollection");
    private static final Set<String> BINARY_STRING_TYPES = Set.of("binary", "varbinary", "tinyblob", "blob",
            "mediumblob", "longblob");

    private MySqlSourceTypes() {
    }

    /**
     * The DMS type of a column.
     *
     * @param dataType          {@code DATA_TYPE}, such as {@code int} or {@code varchar}
     * @param columnType        {@code COLUMN_TYPE}, such as {@code int unsigned} or {@code enum('a','b')}
     * @param length            {@code CHARACTER_MAXIMUM_LENGTH}: the characters of a string, the bytes of a binary
     *                          string, the longest value of an {@code ENUM}, or all the values of a {@code SET} with
     *                          their commas; 0 when the column has none
     * @param precision         {@code NUMERIC_PRECISION}: the digits of a decimal, or the bits of a {@code BIT}
     * @param scale             {@code NUMERIC_SCALE}
     * @param datetimePrecision {@code DATETIME_PRECISION}, the fractional-second digits of a temporal column
     */
    public static DmsDataType toDms(String dataType, String columnType, long length, long precision, long scale,
                                    long datetimePrecision) {
        boolean unsigned = columnType != null && columnType.toLowerCase(Locale.ROOT).contains("unsigned");
        String type = dataType.toLowerCase(Locale.ROOT);
        return switch (type) {
            case "tinyint" -> DmsDataType.of(unsigned ? Name.UINT1 : Name.INT1);
            case "smallint" -> DmsDataType.of(unsigned ? Name.UINT2 : Name.INT2);
            case "mediumint", "int", "integer" -> DmsDataType.of(unsigned ? Name.UINT4 : Name.INT4);
            case "bigint" -> DmsDataType.of(unsigned ? Name.UINT8 : Name.INT8);
            case "decimal", "numeric" -> numeric(precision, scale);
            case "float", "double", "real" -> DmsDataType.of(Name.REAL8);
            case "bit" -> precision <= 1 ? DmsDataType.of(Name.BOOLEAN) : bytes((precision + 7) / 8);
            case "binary", "varbinary" -> bytes(length);
            case "tinyblob" -> bytes(TINY_LENGTH);
            case "blob" -> bytes(BLOB_LENGTH);
            case "mediumblob", "longblob" -> DmsDataType.of(Name.BLOB);
            case "date" -> DmsDataType.of(Name.DATE);
            case "datetime", "timestamp" -> DmsDataType.datetime((int) Math.max(datetimePrecision, 0));
            case "time" -> DmsDataType.string(TIME_TEXT_LENGTH);
            case "year" -> DmsDataType.of(Name.INT2);
            case "char", "varchar", "enum", "set" -> DmsDataType.wstring(clamp(length));
            case "tinytext" -> DmsDataType.wstring(TINY_LENGTH);
            case "text" -> DmsDataType.wstring(BLOB_LENGTH);
            case "mediumtext", "longtext" -> DmsDataType.of(Name.NCLOB);
            case "json" -> DmsDataType.of(Name.CLOB);
            default -> SPATIAL_TYPES.contains(type)
                    ? DmsDataType.of(Name.BLOB)
                    : DmsDataType.string(UNKNOWN_TYPE_LENGTH);
        };
    }

    /** Whether a column of {@code dataType} holds bytes, which are read as hex as a PostgreSQL {@code BYTEA} is. */
    static boolean isBinary(String dataType) {
        String type = dataType.toLowerCase(Locale.ROOT);
        return BINARY_STRING_TYPES.contains(type) || SPATIAL_TYPES.contains(type);
    }

    private static DmsDataType numeric(long precision, long scale) {
        int digits = clamp(precision);
        int fraction = clamp(scale);
        if (digits > MAX_NUMERIC_PRECISION) {
            return DmsDataType.string(DmsDataType.decimalTextLength(digits, fraction));
        }
        return DmsDataType.numeric(digits, fraction);
    }

    private static DmsDataType bytes(long length) {
        return new DmsDataType(Name.BYTES, clamp(length), 0, 0);
    }

    private static int clamp(long value) {
        return (int) Math.min(Math.max(value, 0), Integer.MAX_VALUE);
    }
}

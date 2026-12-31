package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.PostgresNumericTypmod;
import io.floci.aws.services.dms.migration.DmsDataType.Name;
import tools.jackson.databind.JsonNode;

import java.util.Optional;

/**
 * Maps a PostgreSQL column type to the DMS data type, per "Source data types for PostgreSQL" in the DMS User Guide.
 * The type is given as PostgreSQL's catalog records it: the base type's {@code typname}, {@code typtype} and
 * {@code typcategory}, and the column's {@code atttypmod}, so a domain is mapped as the type it is built on.
 */
public final class PostgresSourceTypes {

    /**
     * The length DMS gives a {@code VARCHAR} declared without one: the {@code unboundedVarcharMaxSize} default of
     * the PostgreSQL source. A type the guide does not list is streamed as a string of the same length.
     */
    static final int UNBOUNDED_STRING_LENGTH = 8000;
    /** The guide's mapping of a {@code NUMERIC} declared without precision and scale. */
    static final int UNBOUNDED_NUMERIC_PRECISION = 28;
    static final int UNBOUNDED_NUMERIC_SCALE = 6;
    /** The largest precision a DMS {@code NUMERIC} holds; a wider PostgreSQL numeric becomes a string. */
    static final int MAX_NUMERIC_PRECISION = 38;
    private static final int VARHDRSZ = 4;
    private static final int DEFAULT_TIMESTAMP_SCALE = 6;

    /**
     * The {@code PostgreSQLSettings} that change the mapping.
     *
     * @param mapBooleanAsBoolean {@code MapBooleanAsBoolean}: a boolean stays a boolean rather than becoming the
     *                            strings {@code true} and {@code false}
     * @param mapJsonbAsClob      {@code MapJsonbAsClob}: a {@code JSONB} becomes a {@code CLOB} rather than an
     *                            {@code NCLOB}
     */
    public record Options(boolean mapBooleanAsBoolean, boolean mapJsonbAsClob) {

        public static Options from(JsonNode postgreSqlSettings) {
            return new Options(postgreSqlSettings.path("MapBooleanAsBoolean").asBoolean(false),
                    postgreSqlSettings.path("MapJsonbAsClob").asBoolean(false));
        }
    }

    private PostgresSourceTypes() {
    }

    /**
     * The DMS type of a column.
     *
     * @param typeName     the base type's {@code typname}, such as {@code int4} or {@code varchar}
     * @param typeType     the base type's {@code typtype}: {@code b} base, {@code e} enum, {@code c} composite,
     *                     {@code r} range, {@code m} multirange
     * @param typeCategory the base type's {@code typcategory}; {@code A} for an array
     * @param typmod       the column's {@code atttypmod}, -1 when the type is declared without modifiers
     */
    public static DmsDataType toDms(String typeName, char typeType, char typeCategory, int typmod, Options options) {
        if (typeCategory == 'A' || typeType == 'c') {
            return DmsDataType.of(Name.NCLOB);
        }
        if (typeType == 'e') {
            return DmsDataType.string(64);
        }
        if (typeType == 'r' || typeType == 'm') {
            return DmsDataType.string(255);
        }
        return switch (typeName) {
            case "int2" -> DmsDataType.of(Name.INT2);
            case "int4" -> DmsDataType.of(Name.INT4);
            case "int8" -> DmsDataType.of(Name.INT8);
            case "float4" -> DmsDataType.of(Name.REAL4);
            case "float8" -> DmsDataType.of(Name.REAL8);
            case "numeric" -> numeric(typmod);
            case "money" -> DmsDataType.numeric(38, 4);
            case "bpchar" -> DmsDataType.wstring(typmod < 0 ? 1 : typmod - VARHDRSZ);
            case "varchar" -> DmsDataType.wstring(typmod < 0 ? UNBOUNDED_STRING_LENGTH : typmod - VARHDRSZ);
            case "char" -> DmsDataType.wstring(1);
            case "name" -> DmsDataType.wstring(63);
            case "text", "citext", "json", "hstore" -> DmsDataType.of(Name.NCLOB);
            case "jsonb" -> DmsDataType.of(options.mapJsonbAsClob() ? Name.CLOB : Name.NCLOB);
            case "bytea" -> DmsDataType.of(Name.BLOB);
            case "timestamp", "timestamptz" -> DmsDataType.datetime(typmod < 0 ? DEFAULT_TIMESTAMP_SCALE : typmod);
            case "date" -> DmsDataType.of(Name.DATE);
            case "time", "timetz" -> DmsDataType.of(Name.TIME);
            case "interval" -> DmsDataType.string(128);
            case "bool" -> options.mapBooleanAsBoolean() ? DmsDataType.of(Name.BOOLEAN) : DmsDataType.string(5);
            case "cidr", "inet" -> DmsDataType.string(50);
            case "macaddr" -> DmsDataType.string(18);
            case "bit", "varbit" -> DmsDataType.string(typmod < 0 ? UNBOUNDED_STRING_LENGTH : typmod);
            case "uuid" -> DmsDataType.string(36);
            case "tsvector", "tsquery", "xml", "path", "polygon" -> DmsDataType.of(Name.CLOB);
            case "point", "line", "lseg", "box", "circle" -> DmsDataType.string(255);
            default -> DmsDataType.string(UNBOUNDED_STRING_LENGTH);
        };
    }

    /**
     * A {@code NUMERIC(p,s)} keeps its precision and scale up to precision 38 and is a string beyond it, wide enough
     * for every digit, the sign and the decimal point. PostgreSQL 15 accepts a negative scale, which rounds to the
     * left of the decimal point; such a column holds integers of {@code p - s} digits.
     */
    private static DmsDataType numeric(int typmod) {
        Optional<PostgresNumericTypmod> declared = PostgresNumericTypmod.decode(typmod);
        if (declared.isEmpty()) {
            return DmsDataType.numeric(UNBOUNDED_NUMERIC_PRECISION, UNBOUNDED_NUMERIC_SCALE);
        }
        int precision = declared.get().precision();
        int scale = declared.get().scale();
        if (scale < 0) {
            precision -= scale;
            scale = 0;
        }
        if (precision > MAX_NUMERIC_PRECISION) {
            return DmsDataType.string(DmsDataType.decimalTextLength(precision, scale));
        }
        return DmsDataType.numeric(precision, scale);
    }
}

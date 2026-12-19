package io.floci.aws.services.dms.migration;

import tools.jackson.databind.JsonNode;

/**
 * Maps a DMS data type to the Amazon Redshift column type DMS creates, per "Target data types for Amazon Redshift"
 * in the DMS User Guide. Redshift has no LOB types, so a LOB becomes a {@code VARCHAR} or {@code NVARCHAR} of the
 * task's {@code LobMaxSize}, no larger than the guide allows. Bytes are written as hex, two characters a byte, so a
 * {@code BYTES} column is twice its length, as the guide sizes a {@code BLOB}. The guide stores {@code UINT2} in
 * {@code INT2} and {@code UINT4} in {@code INT4}, where their upper half does not fit; they take the next wider
 * integer instead, so a valid unsigned value cannot fail its table.
 */
public final class RedshiftTargetTypes {

    /** The widest {@code VARCHAR} and {@code NVARCHAR} Redshift accepts, in bytes. */
    static final int MAX_VARCHAR_LENGTH = 65_535;
    /** The guide caps a {@code CLOB} or {@code NCLOB} at 63 KB and a {@code BLOB}, written as hex, at 31 KB. */
    static final int MAX_CLOB_BYTES = 63 * 1024;
    static final int MAX_BLOB_BYTES = 31 * 1024;
    /** A {@code DATETIME} with more fractional digits than a Redshift {@code TIMESTAMP} keeps is a string. */
    private static final int MAX_TIMESTAMP_SCALE = 6;
    private static final int MAX_NUMERIC_SCALE = 37;
    private static final int MAX_NUMERIC_PRECISION = 38;

    /**
     * The {@code RedshiftSettings} that change the mapping.
     *
     * @param mapBooleanAsBoolean {@code MapBooleanAsBoolean}: a {@code BOOLEAN} becomes a {@code BOOL}; it takes
     *                            effect only when the source endpoint sets it too
     */
    public record Options(boolean mapBooleanAsBoolean) {

        public static Options from(JsonNode redshiftSettings) {
            return new Options(redshiftSettings.path("MapBooleanAsBoolean").asBoolean(false));
        }
    }

    private RedshiftTargetTypes() {
    }

    /**
     * The Redshift column type for {@code type}, as it is written in {@code CREATE TABLE}.
     *
     * @param lobMaxSizeKb the task's {@code LobMaxSize}; 0 leaves only the guide's caps
     */
    public static String toRedshift(DmsDataType type, Options options, int lobMaxSizeKb) {
        return switch (type.name()) {
            case BOOLEAN -> options.mapBooleanAsBoolean() ? "BOOL" : "VARCHAR(5)";
            case BYTES -> "VARCHAR(" + varcharLength((int) Math.min(2L * type.length(), MAX_VARCHAR_LENGTH)) + ")";
            case DATE -> "DATE";
            case TIME -> "VARCHAR(20)";
            case DATETIME -> type.scale() <= MAX_TIMESTAMP_SCALE ? "TIMESTAMP" : "VARCHAR(37)";
            case INT1, INT2, UINT1 -> "INT2";
            case INT4, UINT2 -> "INT4";
            case INT8, UINT4 -> "INT8";
            case UINT8 -> "NUMERIC(20,0)";
            case NUMERIC -> numeric(type);
            case REAL4 -> "FLOAT4";
            case REAL8 -> "FLOAT8";
            case STRING -> "VARCHAR(" + varcharLength(type.length()) + ")";
            case WSTRING -> "NVARCHAR(" + varcharLength(type.length()) + ")";
            case CLOB -> "VARCHAR(" + lobBytes(lobMaxSizeKb, MAX_CLOB_BYTES) + ")";
            case NCLOB -> "NVARCHAR(" + lobBytes(lobMaxSizeKb, MAX_CLOB_BYTES) + ")";
            case BLOB -> "VARCHAR(" + lobBytes(lobMaxSizeKb, MAX_BLOB_BYTES) * 2 + ")";
        };
    }

    /**
     * The most a value of a LOB column may take on Redshift, in UTF-8 bytes for a {@code CLOB} or {@code NCLOB} and in
     * hex characters for a {@code BLOB}, or 0 for a type that is not a LOB. DMS in limited LOB mode truncates a LOB to
     * {@code LobMaxSize}, so a longer value is cut to this length rather than failing its table.
     */
    public static int lobLimit(DmsDataType type, int lobMaxSizeKb) {
        return switch (type.name()) {
            case CLOB, NCLOB -> lobBytes(lobMaxSizeKb, MAX_CLOB_BYTES);
            case BLOB -> lobBytes(lobMaxSizeKb, MAX_BLOB_BYTES) * 2;
            default -> 0;
        };
    }

    private static String numeric(DmsDataType type) {
        if (type.scale() > MAX_NUMERIC_SCALE) {
            return "VARCHAR(" + varcharLength(DmsDataType.decimalTextLength(type.precision(), type.scale())) + ")";
        }
        int precision = Math.min(Math.max(type.precision(), Math.max(type.scale(), 1)), MAX_NUMERIC_PRECISION);
        return "NUMERIC(" + precision + "," + type.scale() + ")";
    }

    private static int varcharLength(int length) {
        return Math.min(Math.max(length, 1), MAX_VARCHAR_LENGTH);
    }

    private static int lobBytes(int lobMaxSizeKb, int cap) {
        return lobMaxSizeKb <= 0 ? cap : (int) Math.min((long) lobMaxSizeKb * 1024, cap);
    }
}

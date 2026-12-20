package io.floci.aws.services.dms.migration;

/**
 * A column type in the vocabulary DMS translates through: a source maps its own types to these, and a target maps
 * these to its own. See "Data types for AWS Database Migration Service" in the DMS User Guide.
 *
 * @param length    the length of a {@code STRING}, {@code WSTRING} or {@code BYTES}; 0 otherwise
 * @param precision the precision of a {@code NUMERIC}; 0 otherwise
 * @param scale     the scale of a {@code NUMERIC}, or the fractional-second digits of a {@code DATETIME}
 */
public record DmsDataType(Name name, int length, int precision, int scale) {

    /** The DMS data types. */
    public enum Name {
        BOOLEAN, BYTES, DATE, TIME, DATETIME, INT1, INT2, INT4, INT8, NUMERIC, REAL4, REAL8, STRING, UINT1, UINT2,
        UINT4, UINT8, WSTRING, BLOB, CLOB, NCLOB
    }

    public static DmsDataType of(Name name) {
        return new DmsDataType(name, 0, 0, 0);
    }

    public static DmsDataType string(int length) {
        return new DmsDataType(Name.STRING, length, 0, 0);
    }

    public static DmsDataType wstring(int length) {
        return new DmsDataType(Name.WSTRING, length, 0, 0);
    }

    public static DmsDataType numeric(int precision, int scale) {
        return new DmsDataType(Name.NUMERIC, 0, precision, scale);
    }

    public static DmsDataType datetime(int scale) {
        return new DmsDataType(Name.DATETIME, 0, 0, scale);
    }

    /**
     * The characters the widest value of a {@code NUMERIC(precision, scale)} takes as text: a sign, the integer
     * digits or a lone {@code 0} when the scale is not smaller than the precision, and the point with the
     * fractional digits.
     */
    public static int decimalTextLength(int precision, int scale) {
        int fraction = Math.max(scale, 0);
        int integerDigits = Math.max(precision - fraction, 1);
        return 1 + integerDigits + (fraction > 0 ? 1 + fraction : 0);
    }
}

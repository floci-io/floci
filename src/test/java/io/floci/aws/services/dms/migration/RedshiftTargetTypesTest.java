package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RedshiftTargetTypesTest {

    private static final RedshiftTargetTypes.Options DEFAULTS = new RedshiftTargetTypes.Options(false);

    private static String redshift(DmsDataType type) {
        return RedshiftTargetTypes.toRedshift(type, DEFAULTS, 32);
    }

    @Test
    void integersHoldTheirWholeRangeAndFloatsFollowTheGuide() {
        assertEquals("INT2", redshift(DmsDataType.of(Name.INT1)));
        assertEquals("INT4", redshift(DmsDataType.of(Name.UINT2)));
        assertEquals("INT4", redshift(DmsDataType.of(Name.INT4)));
        assertEquals("INT8", redshift(DmsDataType.of(Name.UINT4)));
        assertEquals("INT8", redshift(DmsDataType.of(Name.INT8)));
        assertEquals("NUMERIC(20,0)", redshift(DmsDataType.of(Name.UINT8)));
        assertEquals("FLOAT4", redshift(DmsDataType.of(Name.REAL4)));
        assertEquals("FLOAT8", redshift(DmsDataType.of(Name.REAL8)));
    }

    @Test
    void numericKeepsScaleUpTo37AndIsAVarcharBeyond() {
        assertEquals("NUMERIC(10,2)", redshift(DmsDataType.numeric(10, 2)));
        assertEquals("NUMERIC(38,37)", redshift(DmsDataType.numeric(38, 37)));
        assertEquals("VARCHAR(41)", redshift(DmsDataType.numeric(38, 38)));
        assertEquals("VARCHAR(43)", redshift(DmsDataType.numeric(2, 40)));
        assertEquals("NUMERIC(5,5)", redshift(DmsDataType.numeric(2, 5)));
    }

    @Test
    void aLobIsLimitedToTheColumnItsLobMaxSizeGivesAndOtherTypesAreNot() {
        assertEquals(32 * 1024, RedshiftTargetTypes.lobLimit(DmsDataType.of(Name.NCLOB), 32));
        assertEquals(RedshiftTargetTypes.MAX_CLOB_BYTES, RedshiftTargetTypes.lobLimit(DmsDataType.of(Name.CLOB), 0));
        assertEquals(2 * 1024 * 2, RedshiftTargetTypes.lobLimit(DmsDataType.of(Name.BLOB), 2));
        assertEquals(0, RedshiftTargetTypes.lobLimit(DmsDataType.wstring(10), 32));
    }

    @Test
    void bytesTakeTwoCharactersEachAsHexUpToTheRedshiftMaximum() {
        assertEquals("VARCHAR(16)", redshift(new DmsDataType(Name.BYTES, 8, 0, 0)));
        assertEquals("VARCHAR(65535)", redshift(new DmsDataType(Name.BYTES, 65_535, 0, 0)));
        assertEquals("VARCHAR(65535)", redshift(new DmsDataType(Name.BYTES, Integer.MAX_VALUE, 0, 0)));
    }

    @Test
    void stringsKeepTheirLengthUpToTheRedshiftMaximum() {
        assertEquals("VARCHAR(50)", redshift(DmsDataType.string(50)));
        assertEquals("VARCHAR(65535)", redshift(DmsDataType.string(70_000)));
        assertEquals("NVARCHAR(20)", redshift(DmsDataType.wstring(20)));
        assertEquals("NVARCHAR(65535)", redshift(DmsDataType.wstring(65_536)));
    }

    @Test
    void temporalTypesFollowTheGuide() {
        assertEquals("DATE", redshift(DmsDataType.of(Name.DATE)));
        assertEquals("VARCHAR(20)", redshift(DmsDataType.of(Name.TIME)));
        assertEquals("TIMESTAMP", redshift(DmsDataType.datetime(6)));
        assertEquals("VARCHAR(37)", redshift(DmsDataType.datetime(9)));
    }

    @Test
    void booleanIsABoolOnlyWithMapBooleanAsBoolean() {
        assertEquals("VARCHAR(5)", redshift(DmsDataType.of(Name.BOOLEAN)));
        assertEquals("BOOL", RedshiftTargetTypes.toRedshift(DmsDataType.of(Name.BOOLEAN),
                new RedshiftTargetTypes.Options(true), 32));
    }

    @Test
    void lobsAreVarcharsOfTheLobMaxSizeWithinTheGuidesCaps() {
        assertEquals("NVARCHAR(32768)", redshift(DmsDataType.of(Name.NCLOB)));
        assertEquals("VARCHAR(32768)", redshift(DmsDataType.of(Name.CLOB)));
        assertEquals("VARCHAR(63488)", redshift(DmsDataType.of(Name.BLOB)));
        assertEquals("NVARCHAR(64512)",
                RedshiftTargetTypes.toRedshift(DmsDataType.of(Name.NCLOB), DEFAULTS, 1024));
        assertEquals("NVARCHAR(64512)", RedshiftTargetTypes.toRedshift(DmsDataType.of(Name.NCLOB), DEFAULTS, 0));
        assertEquals("VARCHAR(2048)", RedshiftTargetTypes.toRedshift(DmsDataType.of(Name.BLOB), DEFAULTS, 1));
    }
}

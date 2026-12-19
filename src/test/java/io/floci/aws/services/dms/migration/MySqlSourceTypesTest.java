package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MySqlSourceTypesTest {

    private static DmsDataType type(String dataType, String columnType) {
        return MySqlSourceTypes.toDms(dataType, columnType, 0, 0, 0, 0);
    }

    @Test
    void integersMapToSignedOrUnsignedDmsTypes() {
        assertEquals(DmsDataType.of(Name.INT1), type("tinyint", "tinyint"));
        assertEquals(DmsDataType.of(Name.UINT1), type("tinyint", "tinyint unsigned"));
        assertEquals(DmsDataType.of(Name.INT2), type("smallint", "smallint"));
        assertEquals(DmsDataType.of(Name.UINT2), type("smallint", "smallint unsigned"));
        assertEquals(DmsDataType.of(Name.INT4), type("mediumint", "mediumint"));
        assertEquals(DmsDataType.of(Name.UINT4), type("mediumint", "mediumint unsigned"));
        assertEquals(DmsDataType.of(Name.INT4), type("int", "int"));
        assertEquals(DmsDataType.of(Name.UINT4), type("int", "int unsigned zerofill"));
        assertEquals(DmsDataType.of(Name.INT8), type("bigint", "bigint"));
        assertEquals(DmsDataType.of(Name.UINT8), type("bigint", "BIGINT UNSIGNED"));
        assertEquals(DmsDataType.of(Name.INT2), type("year", "year"));
    }

    @Test
    void decimalsKeepTheirPrecisionUpTo38AndAreStringsBeyond() {
        assertEquals(DmsDataType.numeric(10, 0), MySqlSourceTypes.toDms("decimal", "decimal(10,0)", 0, 10, 0, 0));
        assertEquals(DmsDataType.numeric(38, 4), MySqlSourceTypes.toDms("decimal", "decimal(38,4)", 0, 38, 4, 0));
        assertEquals(DmsDataType.string(DmsDataType.decimalTextLength(65, 30)),
                MySqlSourceTypes.toDms("decimal", "decimal(65,30)", 0, 65, 30, 0));
        assertEquals(DmsDataType.of(Name.REAL8), type("float", "float"));
        assertEquals(DmsDataType.of(Name.REAL8), type("double", "double"));
    }

    @Test
    void bitIsABooleanAloneAndBytesWider() {
        assertEquals(DmsDataType.of(Name.BOOLEAN), MySqlSourceTypes.toDms("bit", "bit(1)", 0, 1, 0, 0));
        assertEquals(new DmsDataType(Name.BYTES, 8, 0, 0), MySqlSourceTypes.toDms("bit", "bit(64)", 0, 64, 0, 0));
        assertEquals(new DmsDataType(Name.BYTES, 2, 0, 0), MySqlSourceTypes.toDms("bit", "bit(9)", 0, 9, 0, 0));
    }

    @Test
    void stringsAndTextsFollowTheGuide() {
        assertEquals(DmsDataType.wstring(45), MySqlSourceTypes.toDms("varchar", "varchar(45)", 45, 0, 0, 0));
        assertEquals(DmsDataType.wstring(10), MySqlSourceTypes.toDms("char", "char(10)", 10, 0, 0, 0));
        assertEquals(DmsDataType.wstring(255), type("tinytext", "tinytext"));
        assertEquals(DmsDataType.wstring(65_535), type("text", "text"));
        assertEquals(DmsDataType.of(Name.NCLOB), type("mediumtext", "mediumtext"));
        assertEquals(DmsDataType.of(Name.NCLOB), MySqlSourceTypes.toDms("longtext", "longtext", 4_294_967_295L,
                0, 0, 0));
        assertEquals(DmsDataType.of(Name.CLOB), type("json", "json"));
    }

    @Test
    void enumAndSetAreSizedByTheLengthMySqlReportsForThem() {
        assertEquals(DmsDataType.wstring(6), MySqlSourceTypes.toDms("enum", "enum('small','medium')", 6, 0, 0, 0));
        assertEquals(DmsDataType.wstring(9), MySqlSourceTypes.toDms("set", "set('a','bb','cccc')", 9, 0, 0, 0));
    }

    @Test
    void binaryStringsAndSpatialTypesMapToBytesOrBlob() {
        assertEquals(new DmsDataType(Name.BYTES, 16, 0, 0),
                MySqlSourceTypes.toDms("binary", "binary(16)", 16, 0, 0, 0));
        assertEquals(new DmsDataType(Name.BYTES, 4000, 0, 0),
                MySqlSourceTypes.toDms("varbinary", "varbinary(4000)", 4000, 0, 0, 0));
        assertEquals(new DmsDataType(Name.BYTES, 255, 0, 0), type("tinyblob", "tinyblob"));
        assertEquals(new DmsDataType(Name.BYTES, 65_535, 0, 0), type("blob", "blob"));
        assertEquals(DmsDataType.of(Name.BLOB), type("mediumblob", "mediumblob"));
        assertEquals(DmsDataType.of(Name.BLOB), type("longblob", "longblob"));
        assertEquals(DmsDataType.of(Name.BLOB), type("point", "point"));
        assertEquals(DmsDataType.of(Name.BLOB), type("geometrycollection", "geometrycollection"));
        assertTrue(MySqlSourceTypes.isBinary("POINT"));
        assertTrue(MySqlSourceTypes.isBinary("varbinary"));
        assertFalse(MySqlSourceTypes.isBinary("varchar"));
    }

    @Test
    void temporalTypesKeepTheirFractionalDigitsAndTimeIsAString() {
        assertEquals(DmsDataType.of(Name.DATE), type("date", "date"));
        assertEquals(DmsDataType.datetime(0), MySqlSourceTypes.toDms("datetime", "datetime", 0, 0, 0, 0));
        assertEquals(DmsDataType.datetime(5), MySqlSourceTypes.toDms("datetime", "datetime(5)", 0, 0, 0, 5));
        assertEquals(DmsDataType.datetime(6), MySqlSourceTypes.toDms("timestamp", "timestamp(6)", 0, 0, 0, 6));
        assertEquals(DmsDataType.string(MySqlSourceTypes.TIME_TEXT_LENGTH), type("time", "time(6)"));
    }

    @Test
    void aTypeTheGuideDoesNotListIsAString() {
        assertEquals(DmsDataType.string(MySqlSourceTypes.UNKNOWN_TYPE_LENGTH), type("vector", "vector(3)"));
    }

    @Test
    void mappedTypesBecomeTheRedshiftTypesTheTargetGuideGives() {
        RedshiftTargetTypes.Options options = new RedshiftTargetTypes.Options(false);
        assertEquals("NUMERIC(20,0)", RedshiftTargetTypes.toRedshift(type("bigint", "bigint unsigned"), options, 32));
        assertEquals("INT2", RedshiftTargetTypes.toRedshift(type("tinyint", "tinyint"), options, 32));
        assertEquals("NVARCHAR(45)", RedshiftTargetTypes.toRedshift(
                MySqlSourceTypes.toDms("varchar", "varchar(45)", 45, 0, 0, 0), options, 32));
        assertEquals("VARCHAR(32)", RedshiftTargetTypes.toRedshift(
                MySqlSourceTypes.toDms("binary", "binary(16)", 16, 0, 0, 0), options, 32));
        assertEquals("VARCHAR(17)", RedshiftTargetTypes.toRedshift(type("time", "time"), options, 32));
        assertEquals("VARCHAR(32768)", RedshiftTargetTypes.toRedshift(type("json", "json"), options, 32));
    }
}

package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.services.redshift.spectrum.FederatedMysqlTypes.SourceColumn;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;

class FederatedMysqlTypesTest {

    private static FederatedColumn map(String dataType, String columnType) {
        return FederatedMysqlTypes.map(new SourceColumn("c", dataType, columnType, null, null, null, null, true));
    }

    private static FederatedColumn mapNumeric(String dataType, String columnType, long precision, long scale) {
        return FederatedMysqlTypes.map(new SourceColumn("c", dataType, columnType, null, null, precision, scale, true));
    }

    private static FederatedColumn mapText(String dataType, String columnType, long length) {
        return FederatedMysqlTypes.map(new SourceColumn("c", dataType, columnType, length, null, null, null, true));
    }

    @Test
    void mapsTinyintOneToBooleanReadAsAComparison() {
        FederatedColumn flag = map("tinyint", "tinyint(1)");
        assertThat(flag.redshiftType(), equalTo("BOOLEAN"));
        assertThat(flag.selectExpression(), equalTo("(`c` <> 0)"));
        assertThat(map("tinyint", "tinyint(1) unsigned").redshiftType(), equalTo("BOOLEAN"));
        assertThat(map("tinyint", "tinyint").redshiftType(), equalTo("SMALLINT"));
        assertThat(map("tinyint", "tinyint(4)").redshiftType(), equalTo("SMALLINT"));
        assertThat(map("tinyint", "tinyint unsigned").redshiftType(), equalTo("SMALLINT"));
    }

    @Test
    void widensUnsignedIntegers() {
        assertThat(map("smallint", "smallint").redshiftType(), equalTo("SMALLINT"));
        assertThat(map("smallint", "smallint unsigned").redshiftType(), equalTo("INTEGER"));
        assertThat(map("mediumint", "mediumint").redshiftType(), equalTo("INTEGER"));
        assertThat(map("mediumint", "mediumint unsigned").redshiftType(), equalTo("INTEGER"));
        assertThat(map("int", "int").redshiftType(), equalTo("INTEGER"));
        assertThat(map("int", "int unsigned").redshiftType(), equalTo("BIGINT"));
        assertThat(map("bigint", "bigint").redshiftType(), equalTo("BIGINT"));
        FederatedColumn unsignedBig = map("bigint", "bigint unsigned");
        assertThat(unsignedBig.redshiftType(), equalTo("DECIMAL(20,0)"));
        assertThat(unsignedBig.readAsText(), equalTo(false));
        assertThat(unsignedBig.selectExpression(), equalTo("`c`"));
    }

    @Test
    void mapsDecimalWithinRedshiftPrecisionAndReadsWiderAsText() {
        assertThat(mapNumeric("decimal", "decimal(10,2)", 10, 2).redshiftType(), equalTo("DECIMAL(10,2)"));
        assertThat(mapNumeric("decimal", "decimal(38,0) unsigned", 38, 0).redshiftType(),
                equalTo("DECIMAL(38,0)"));
        FederatedColumn wide = mapNumeric("decimal", "decimal(65,30)", 65, 30);
        assertThat(wide.redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(wide.selectExpression(), equalTo("CAST(`c` AS CHAR)"));
    }

    @Test
    void mapsFloatingPointAndCharacterTypes() {
        assertThat(map("float", "float").redshiftType(), equalTo("REAL"));
        assertThat(map("double", "double").redshiftType(), equalTo("DOUBLE PRECISION"));
        assertThat(mapText("char", "char(8)", 8).redshiftType(), equalTo("CHAR(8)"));
        assertThat(mapText("char", "char(0)", 0).redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(mapText("varchar", "varchar(255)", 255).redshiftType(), equalTo("VARCHAR(255)"));
        assertThat(mapText("varchar", "varchar(255)", 255).selectExpression(), equalTo("CAST(`c` AS CHAR)"));
    }

    @Test
    void readsZeroDatesAsNullAndTemporalTypesAsText() {
        FederatedColumn date = map("date", "date");
        assertThat(date.redshiftType(), equalTo("DATE"));
        assertThat(date.selectExpression(), equalTo(
                "CASE WHEN CAST(`c` AS CHAR) LIKE '0000-00-00%' THEN NULL ELSE CAST(`c` AS CHAR) END"));
        assertThat(map("datetime", "datetime(6)").redshiftType(), equalTo("TIMESTAMP"));
        assertThat(map("timestamp", "timestamp").redshiftType(), equalTo("TIMESTAMP"));
        assertThat(map("time", "time").redshiftType(), equalTo("TIME"));
        FederatedColumn year = map("year", "year");
        assertThat(year.redshiftType(), equalTo("VARCHAR(4)"));
        assertThat(year.selectExpression(), equalTo("CAST(`c` AS CHAR)"));
    }

    @Test
    void readsBinaryBitAndSpatialAsText() {
        assertThat(mapNumeric("bit", "bit(8)", 8, 0).selectExpression(), equalTo("LPAD(BIN(`c`), 8, '0')"));
        assertThat(map("bit", "bit").selectExpression(), equalTo("LPAD(BIN(`c`), 1, '0')"));
        for (String binary : List.of("binary", "varbinary", "tinyblob", "blob", "mediumblob", "longblob")) {
            FederatedColumn mapped = map(binary, binary);
            assertThat(binary, mapped.redshiftType(), equalTo("VARCHAR(65535)"));
            assertThat(binary, mapped.selectExpression(), equalTo("HEX(`c`)"));
        }
        assertThat(map("point", "point").selectExpression(), equalTo("ST_AsText(`c`)"));
        assertThat(map("geomcollection", "geomcollection").selectExpression(), equalTo("ST_AsText(`c`)"));
    }

    @Test
    void readsTextEnumSetAndJsonAsVarchar() {
        for (String type : List.of("tinytext", "text", "mediumtext", "longtext", "enum", "set", "json")) {
            FederatedColumn mapped = map(type, type);
            assertThat(type, mapped.redshiftType(), equalTo("VARCHAR(65535)"));
            assertThat(type, mapped.readAsText(), equalTo(true));
            assertThat(type, mapped.selectExpression(), equalTo("CAST(`c` AS CHAR)"));
        }
    }

    @Test
    void quotesIdentifiersWithBackticks() {
        FederatedColumn column = FederatedMysqlTypes.map(
                new SourceColumn("odd`name", "int", "int", null, null, null, null, false));
        assertThat(column.selectExpression(), equalTo("`odd``name`"));
        assertThat(column.columnDefinition(), equalTo("\"odd`name\" INTEGER"));
        assertThat(column.nullable(), equalTo(false));
    }

    @Test
    void acceptsTimeOnlyBetweenMidnightAndTwentyFourHours() {
        assertThat(FederatedMysqlTypes.timeInRange("00:00:00"), equalTo(true));
        assertThat(FederatedMysqlTypes.timeInRange("23:59:59.999999"), equalTo(true));
        assertThat(FederatedMysqlTypes.timeInRange("24:00:00"), equalTo(true));
        assertThat(FederatedMysqlTypes.timeInRange("24:00:00.000000"), equalTo(true));
        assertThat(FederatedMysqlTypes.timeInRange("24:00:01"), equalTo(false));
        assertThat(FederatedMysqlTypes.timeInRange("838:59:59"), equalTo(false));
        assertThat(FederatedMysqlTypes.timeInRange("-01:00:00"), equalTo(false));
    }

    @Test
    void sizesCharacterColumnsInBytesOfTheirCharacterSet() {
        FederatedColumn utf8mb4 = FederatedMysqlTypes.map(
                new SourceColumn("c", "varchar", "varchar(255)", 255L, 1020L, null, null, true));
        assertThat(utf8mb4.redshiftType(), equalTo("VARCHAR(1020)"));
        FederatedColumn latin1 = FederatedMysqlTypes.map(
                new SourceColumn("c", "char", "char(10)", 10L, 10L, null, null, true));
        assertThat(latin1.redshiftType(), equalTo("CHAR(10)"));
        FederatedColumn tooWide = FederatedMysqlTypes.map(
                new SourceColumn("c", "varchar", "varchar(20000)", 20000L, 80000L, null, null, true));
        assertThat(tooWide.redshiftType(), equalTo("VARCHAR(65535)"));
    }
}

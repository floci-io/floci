package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dms.migration.DmsDataType.Name;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PostgresSourceTypesTest {

    private static final PostgresSourceTypes.Options DEFAULTS = new PostgresSourceTypes.Options(false, false);
    private static final int VARHDRSZ = 4;

    private static DmsDataType base(String typeName, int typmod) {
        return PostgresSourceTypes.toDms(typeName, 'b', 'N', typmod, DEFAULTS);
    }

    private static int numericTypmod(int precision, int scale) {
        return ((precision << 16) | (scale & 0x7ff)) + VARHDRSZ;
    }

    @Test
    void integersAndFloatsMapToTheirSizedDmsTypes() {
        assertEquals(DmsDataType.of(Name.INT2), base("int2", -1));
        assertEquals(DmsDataType.of(Name.INT4), base("int4", -1));
        assertEquals(DmsDataType.of(Name.INT8), base("int8", -1));
        assertEquals(DmsDataType.of(Name.REAL4), base("float4", -1));
        assertEquals(DmsDataType.of(Name.REAL8), base("float8", -1));
        assertEquals(DmsDataType.numeric(38, 4), base("money", -1));
    }

    @Test
    void numericKeepsPrecisionUpTo38AndBecomesAStringBeyond() {
        assertEquals(DmsDataType.numeric(10, 2), base("numeric", numericTypmod(10, 2)));
        assertEquals(DmsDataType.numeric(38, 0), base("numeric", numericTypmod(38, 0)));
        assertEquals(DmsDataType.string(41), base("numeric", numericTypmod(39, 5)));
        assertEquals(DmsDataType.numeric(2, 5), base("numeric", numericTypmod(2, 5)));
        assertEquals(DmsDataType.string(43), base("numeric", numericTypmod(39, 40)));
    }

    @Test
    void numericWithoutPrecisionIsTheDocumentedNumeric28Scale6() {
        assertEquals(DmsDataType.numeric(28, 6), base("numeric", -1));
    }

    @Test
    void numericWithANegativeScaleHoldsIntegersOfPrecisionMinusScaleDigits() {
        assertEquals(DmsDataType.numeric(5, 0), base("numeric", numericTypmod(2, -3)));
    }

    @Test
    void charactersMapToWstringsOfTheirDeclaredLength() {
        assertEquals(DmsDataType.wstring(1), base("bpchar", -1));
        assertEquals(DmsDataType.wstring(10), base("bpchar", 10 + VARHDRSZ));
        assertEquals(DmsDataType.wstring(20), base("varchar", 20 + VARHDRSZ));
        assertEquals(DmsDataType.wstring(PostgresSourceTypes.UNBOUNDED_STRING_LENGTH), base("varchar", -1));
        assertEquals(DmsDataType.of(Name.NCLOB), base("text", -1));
        assertEquals(DmsDataType.of(Name.NCLOB), base("citext", -1));
    }

    @Test
    void temporalTypesFollowTheGuide() {
        assertEquals(DmsDataType.datetime(6), base("timestamp", -1));
        assertEquals(DmsDataType.datetime(3), base("timestamptz", 3));
        assertEquals(DmsDataType.of(Name.DATE), base("date", -1));
        assertEquals(DmsDataType.of(Name.TIME), base("time", -1));
        assertEquals(DmsDataType.of(Name.TIME), base("timetz", -1));
        assertEquals(DmsDataType.string(128), base("interval", -1));
    }

    @Test
    void booleanIsAFiveCharacterStringUnlessMapBooleanAsBooleanIsSet() {
        assertEquals(DmsDataType.string(5), base("bool", -1));
        assertEquals(DmsDataType.of(Name.BOOLEAN), PostgresSourceTypes.toDms("bool", 'b', 'B', -1,
                PostgresSourceTypes.Options.from(JacksonConfig.jsonMapper().readTree(
                        "{\"MapBooleanAsBoolean\":true}"))));
    }

    @Test
    void jsonbIsAnNclobUnlessMapJsonbAsClobIsSet() {
        assertEquals(DmsDataType.of(Name.NCLOB), base("jsonb", -1));
        assertEquals(DmsDataType.of(Name.NCLOB), base("json", -1));
        assertEquals(DmsDataType.of(Name.CLOB), PostgresSourceTypes.toDms("jsonb", 'b', 'U', -1,
                new PostgresSourceTypes.Options(false, true)));
    }

    @Test
    void networkGeometricAndOtherTypesFollowTheGuide() {
        assertEquals(DmsDataType.of(Name.BLOB), base("bytea", -1));
        assertEquals(DmsDataType.string(50), base("inet", -1));
        assertEquals(DmsDataType.string(50), base("cidr", -1));
        assertEquals(DmsDataType.string(18), base("macaddr", -1));
        assertEquals(DmsDataType.string(8), base("bit", 8));
        assertEquals(DmsDataType.string(36), base("uuid", -1));
        assertEquals(DmsDataType.of(Name.CLOB), base("xml", -1));
        assertEquals(DmsDataType.of(Name.CLOB), base("tsvector", -1));
        assertEquals(DmsDataType.of(Name.CLOB), base("polygon", -1));
        assertEquals(DmsDataType.string(255), base("point", -1));
        assertEquals(DmsDataType.string(255), base("circle", -1));
        assertEquals(DmsDataType.of(Name.NCLOB), base("hstore", -1));
    }

    @Test
    void arraysCompositesEnumsAndRangesAreMappedByKind() {
        assertEquals(DmsDataType.of(Name.NCLOB), PostgresSourceTypes.toDms("_int4", 'b', 'A', -1, DEFAULTS));
        assertEquals(DmsDataType.of(Name.NCLOB), PostgresSourceTypes.toDms("address", 'c', 'C', -1, DEFAULTS));
        assertEquals(DmsDataType.string(64), PostgresSourceTypes.toDms("mood", 'e', 'E', -1, DEFAULTS));
        assertEquals(DmsDataType.string(255), PostgresSourceTypes.toDms("int4range", 'r', 'R', -1, DEFAULTS));
    }

    @Test
    void aTypeTheGuideDoesNotListIsStreamedAsAString() {
        assertEquals(DmsDataType.string(PostgresSourceTypes.UNBOUNDED_STRING_LENGTH), base("pg_lsn", -1));
    }
}

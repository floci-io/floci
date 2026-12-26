package io.floci.aws.services.athena;

import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TrinoCastTranslatorTest {

    @Test
    void writesNestedTypesInDuckDbSyntax() {
        assertCast("JSON[]", "ARRAY<JSON>");
        assertCast("varchar(10)[][]", "array(array(varchar(10)))");
        assertCast("integer[]", "integer array");
        assertCast("MAP(varchar, bigint[])", "MAP<varchar, ARRAY(bigint)>");
        assertCast("MAP(varchar, bigint[])", "map(varchar, array(bigint))");
        assertCast("STRUCT(a bigint, \"b c\" varchar[], field2 timestamp with time zone, field3 double precision)",
                "ROW(a bigint, \"b c\" ARRAY(varchar), timestamp(3) with time zone, double precision)");
        assertCast("STRUCT(\"a\"\"b,(c\" JSON)", "ROW(\"a\"\"b,(c\" JSON)");
    }

    @Test
    void keepsTheSizeOfAnArray() {
        assertCast("integer[2]", "integer ARRAY[2]");
        assertCast("JSON[][3]", "ARRAY<JSON> array [ 3 ]");
        assertCast("MAP(varchar, bigint[2][])", "MAP<varchar, bigint ARRAY[2] ARRAY>");
    }

    @Test
    void dropsThePrecisionOnlyOfATypeWithATimeZone() {
        assertCast("timestamp with time zone", "timestamp(6) with time zone");
        assertCast("TIME WITH TIME ZONE", "TIME ( 3 ) WITH TIME ZONE");
        assertCast("timestamp(6)", "timestamp(6)");
        assertCast("decimal(10, 2)", "decimal(10, 2)");
    }

    @Test
    void writesEachCastWhereverItStands() {
        assertEquals("WITH c AS (SELECT CASE WHEN TRY_CAST(CAST(x AS JSON[]) AS bigint[]) IS NULL THEN 1 END FROM t)\n"
                        + "SELECT * FROM c JOIN u ON c.a = CAST(u.a AS MAP(varchar, bigint)) ORDER BY cast(b AS JSON[])",
                TrinoCastTranslator.translate(
                        "WITH c AS (SELECT CASE WHEN TRY_CAST(CAST(x AS ARRAY(JSON)) AS ARRAY<bigint>) IS NULL THEN 1 END FROM t)\n"
                        + "SELECT * FROM c JOIN u ON c.a = CAST(u.a AS MAP<varchar, bigint>) ORDER BY cast(b AS ARRAY<JSON>)"));
    }

    @Test
    void readsTheTypeWhereTheTextIsAmbiguous() {
        assertEquals("SELECT CAST(a < b AS JSON[]) FROM t",
                TrinoCastTranslator.translate("SELECT CAST(a < b AS ARRAY<JSON>) FROM t"));
        assertEquals("SELECT CAST /* to a list */ (x AS -- list\n JSON[] /* done */) FROM t",
                TrinoCastTranslator.translate("SELECT CAST /* to a list */ (x AS -- list\n ARRAY<JSON> /* done */) FROM t"));
    }

    @Test
    void leavesEverythingElseAsWritten() {
        String sql = "  SELECT 'CAST(x AS ARRAY<JSON>)', \"CAST(x AS ARRAY<JSON>)\", /* CAST(x AS ARRAY<JSON>) */ a  -- end";

        assertEquals(sql, TrinoCastTranslator.translate(sql));
    }

    @Test
    void countsCharactersPastTheBasicPlane() {
        assertEquals("SELECT '\uD83D\uDE00', CAST(x AS JSON[]), '\uD83D\uDE00' FROM t",
                TrinoCastTranslator.translate("SELECT '\uD83D\uDE00', CAST(x AS ARRAY<JSON>), '\uD83D\uDE00' FROM t"));
    }

    @Test
    void doesNotReadWhatTrinoRefuses() {
        assertThrows(ParseCancellationException.class, () -> TrinoCastTranslator.translate("SELECT CAST(x AS ARRAY<JSON>"));
        assertThrows(ParseCancellationException.class, () -> TrinoCastTranslator.translate("SELECT CAST(x AS JSON[])"));
    }

    private static void assertCast(String duckDb, String trino) {
        assertEquals("SELECT CAST(x AS " + duckDb + ") FROM t",
                TrinoCastTranslator.translate("SELECT CAST(x AS " + trino + ") FROM t"));
    }
}

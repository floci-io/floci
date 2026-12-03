package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class DerivedTableAliasesTest {

    @Test
    void namesTheSparkConnectorsUnnamedDerivedTable() {
        assertEquals("SELECT * FROM (SELECT * FROM \"t\" AS \"RCQ_ALIAS\") AS \"floci_derived_1\"",
                DerivedTableAliases.nameUnnamed("SELECT * FROM (SELECT * FROM \"t\" AS \"RCQ_ALIAS\")"));
    }

    @Test
    void namesEachUnnamedDerivedTableBeforeTheClauseThatFollowsIt() {
        assertEquals("SELECT * FROM (SELECT a FROM (SELECT 1 AS a) AS \"floci_derived_1\") AS \"floci_derived_2\""
                        + " WHERE a > 0",
                DerivedTableAliases.nameUnnamed("SELECT * FROM (SELECT a FROM (SELECT 1 AS a)) WHERE a > 0"));
        assertEquals("SELECT * FROM t JOIN (SELECT 1 AS id) AS \"floci_derived_1\" ON t.id = 1",
                DerivedTableAliases.nameUnnamed("SELECT * FROM t JOIN (SELECT 1 AS id) ON t.id = 1"));
        assertEquals("SELECT EXTRACT(year FROM d) FROM (SELECT current_date AS d) AS \"floci_derived_1\"",
                DerivedTableAliases.nameUnnamed("SELECT EXTRACT(year FROM d) FROM (SELECT current_date AS d)"));
        assertEquals("select * from (with c as (select 1) select * from c) AS \"floci_derived_1\" order by 1",
                DerivedTableAliases.nameUnnamed("select * from (with c as (select 1) select * from c) order by 1"));
    }

    @Test
    void leavesNamedDerivedTablesJoinsAndOtherParenthesesAlone() {
        for (String sql : new String[] {
                "SELECT * FROM (SELECT 1) AS x",
                "SELECT * FROM (SELECT 1) x WHERE true",
                "SELECT * FROM (SELECT 1) \"x\"",
                "SELECT * FROM (a JOIN b ON a.id = b.id)",
                "SELECT count(*), (SELECT 1) FROM t WHERE id IN (SELECT id FROM u)",
                "SELECT '(from (select 1))' FROM t",
                "SELECT 1 WHERE 1 IS DISTINCT FROM (SELECT 2)",
                "SELECT a FROM t WHERE a IS NOT DISTINCT FROM (SELECT max(a) FROM t)",
                "SELECT EXTRACT(year FROM (SELECT current_date))",
                "SELECT substring(name FROM (SELECT 1)) FROM t",
                "SELECT \"from (select\" FROM t"}) {
            assertSame(sql, DerivedTableAliases.nameUnnamed(sql), sql);
        }
    }
}

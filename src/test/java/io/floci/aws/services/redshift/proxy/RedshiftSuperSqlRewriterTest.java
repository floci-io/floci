package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.SuperColumnResolver;
import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.TableRef;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftSuperSqlRewriterTest {

    private static final SuperColumnResolver EVENTS = (schema, table) -> {
        if ("events".equals(table)) {
            return Set.of("doc", "meta");
        }
        if ("doc".equals(table)) {
            return Set.of("doc");
        }
        return Set.of();
    };

    @Test
    void rewritesUnqualifiedAndQualifiedNavigation() {
        assertEquals(
                "SELECT floci_internal.super_field(doc, 'a') FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field("
                        + "floci_internal.super_subscript("
                        + "floci_internal.super_field(doc, 'a'), 0), 'b') FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a[0].b FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field("
                        + "floci_internal.super_subscript("
                        + "floci_internal.super_field(t.doc, 'a'), 0), 'b') FROM events t",
                RedshiftSuperSqlRewriter.rewrite("SELECT t.doc.a[0].b FROM events t", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(myschema.events.doc, 'a') FROM myschema.events",
                RedshiftSuperSqlRewriter.rewrite("SELECT myschema.events.doc.a FROM myschema.events", EVENTS));
    }

    @Test
    void rewritesBracketStringMixedCaseAndDynamicSubscript() {
        assertEquals(
                "SELECT floci_internal.super_subscript(doc, 'k') FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc['k'] FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'MixedCase') FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.\"MixedCase\" FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'mixedcase') FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.MixedCase FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_subscript(doc, i + 1) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc[i + 1] FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_subscript("
                        + "floci_internal.super_field(doc, 'arr'), "
                        + "floci_internal.super_to_int4(floci_internal.super_field(doc, 'idx'))) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.arr[doc.idx::int] FROM events", EVENTS));
    }

    @Test
    void disambiguatesTableAliasesAndNonSuperColumns() {
        assertEquals(
                "SELECT t.id FROM events t",
                RedshiftSuperSqlRewriter.rewrite("SELECT t.id FROM events t", EVENTS));

        assertEquals(
                "SELECT doc.id FROM events doc",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.id FROM events doc", EVENTS));

        assertEquals(
                "SELECT doc.id, floci_internal.super_to_int4(floci_internal.super_field(doc.doc, 'a')) FROM doc",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.id, doc.doc.a::int FROM doc", EVENTS));
    }

    @Test
    void rewritesAcrossClausesAndDml() {
        String sql = "SELECT floci_internal.super_field(e.doc, 'k') "
                + "FROM events e JOIN orders o ON o.id = floci_internal.super_to_int4(floci_internal.super_field(e.doc, 'oid')) "
                + "WHERE floci_internal.super_to_text(floci_internal.super_field(e.doc, 'status')) = 'ok' "
                + "GROUP BY floci_internal.super_to_text(floci_internal.super_field(e.doc, 'k')) "
                + "HAVING COUNT(*) > 1 "
                + "ORDER BY floci_internal.super_to_text(floci_internal.super_field(e.doc, 'k'))";
        String input = "SELECT e.doc.k "
                + "FROM events e JOIN orders o ON o.id = e.doc.oid::int "
                + "WHERE e.doc.status::varchar = 'ok' "
                + "GROUP BY e.doc.k::varchar "
                + "HAVING COUNT(*) > 1 "
                + "ORDER BY e.doc.k::varchar";
        assertEquals(sql, RedshiftSuperSqlRewriter.rewrite(input, EVENTS));

        assertEquals(
                "UPDATE events SET status = floci_internal.super_to_text(floci_internal.super_field(doc, 's')) "
                        + "WHERE floci_internal.super_to_int4(floci_internal.super_field(doc, 'id')) = 1",
                RedshiftSuperSqlRewriter.rewrite(
                        "UPDATE events SET status = doc.s::varchar WHERE doc.id::int = 1", EVENTS));
    }

    @Test
    void propagatesSuperThroughCteDerivedTableStarCorrelatedAndUnion() {
        assertEquals(
                "WITH c AS (SELECT doc AS d FROM events) "
                        + "SELECT floci_internal.super_field(d, 'a') FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT doc AS d FROM events) SELECT d.a FROM c", EVENTS));

        assertEquals(
                "WITH c AS (SELECT * FROM events) "
                        + "SELECT floci_internal.super_field(doc, 'a') FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT * FROM events) SELECT doc.a FROM c", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(sub.doc, 'a') FROM (SELECT doc FROM events) sub",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT sub.doc.a FROM (SELECT doc FROM events) sub", EVENTS));

        assertEquals(
                "SELECT 1 FROM events a WHERE EXISTS "
                        + "(SELECT 1 FROM orders b WHERE b.id = floci_internal.super_to_int4(floci_internal.super_field(a.doc, 'id')))",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT 1 FROM events a WHERE EXISTS "
                                + "(SELECT 1 FROM orders b WHERE b.id = a.doc.id::int)", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'a') FROM events "
                        + "UNION ALL SELECT floci_internal.super_field(meta, 'b') FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT doc.a FROM events UNION ALL SELECT meta.b FROM events", EVENTS));
    }

    @Test
    void rewritesInlineJsonParseAndParenthesizedSuperCast() {
        assertEquals(
                "SELECT floci_internal.super_subscript("
                        + "floci_internal.super_field(JSON_PARSE('{\"a\":[1,2]}'), 'a'), 1)",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT JSON_PARSE('{\"a\":[1,2]}').a[1]", SuperColumnResolver.EMPTY));

        assertEquals(
                "SELECT floci_internal.super_field(('{\"a\":1}'::super), 'a')",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT ('{\"a\":1}'::super).a", SuperColumnResolver.EMPTY));
    }

    @Test
    void rewritesLaxCastsAndLeavesSuperCastUntouched() {
        assertEquals(
                "SELECT floci_internal.super_to_text(floci_internal.super_field(doc, 'name')) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.name::varchar FROM events", EVENTS));

        assertEquals(
                "SELECT (floci_internal.super_to_text(floci_internal.super_field(doc, 'name')))::varchar(20) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.name::varchar(20) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int4(floci_internal.super_field(doc, 'n')) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::int FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int8(floci_internal.super_field(doc, 'n')) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::bigint FROM events", EVENTS));

        assertEquals(
                "SELECT (floci_internal.super_to_numeric(floci_internal.super_field(doc, 'p')))::numeric(10,2) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.p::numeric(10,2) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_bool(floci_internal.super_field(doc, 'b')) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.b::boolean FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int4(floci_internal.super_field(doc, 'n')) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT CAST(doc.n AS integer) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_text(doc) FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc::varchar FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'a')::super FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a::super FROM events", EVENTS));
    }

    @Test
    void leavesLiteralsCommentsDdlAndNonSuperColumnsUntouched() {
        String literal = "SELECT 'doc.a' FROM events";
        assertEquals(literal, RedshiftSuperSqlRewriter.rewrite(literal, EVENTS));

        String comment = "SELECT /* doc.a */ id FROM events";
        assertEquals(comment, RedshiftSuperSqlRewriter.rewrite(comment, EVENTS));

        assertFalse(RedshiftSuperSqlRewriter.mightContainSuperNavigation(
                "CREATE TABLE events (id INT, doc SUPER)"));
        assertTrue(RedshiftSuperSqlRewriter.mightContainSuperNavigation(
                "CREATE TABLE events_copy AS SELECT doc.a FROM events"));
    }

    @Test
    void extractTableReferencesExcludesCtes() {
        Set<TableRef> refs = RedshiftSuperSqlRewriter.extractTableReferences(
                "WITH c AS (SELECT doc FROM events) SELECT d.a FROM c JOIN public.orders o ON o.id = 1");
        assertEquals(Set.of(new TableRef(null, "events"), new TableRef("public", "orders")), refs);
    }

    @Test
    void preservesOuterTableNameInCorrelatedSubquery() {
        String sql = "SELECT 1 FROM doc WHERE EXISTS (SELECT 1 FROM orders o WHERE o.id = doc.id)";
        assertEquals(sql, RedshiftSuperSqlRewriter.rewrite(sql, EVENTS));
    }

    @Test
    void handlesKeywordNamedJsonFields() {
        assertEquals(
                "SELECT floci_internal.super_field(doc, 'order'), "
                        + "floci_internal.super_field(doc, 'from'), "
                        + "floci_internal.super_field(doc, 'where') FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.order, doc.from, doc.where FROM events", EVENTS));

        Set<TableRef> refs = RedshiftSuperSqlRewriter.extractTableReferences(
                "SELECT doc.from, doc.order FROM events");
        assertEquals(Set.of(new TableRef(null, "events")), refs);
    }

    @Test
    void rewritesNestedExpressionsInsideJsonParseAndParentheses() {
        assertEquals(
                "SELECT floci_internal.super_field("
                        + "JSON_PARSE(floci_internal.super_to_text(floci_internal.super_field(doc, 'raw'))), 'a') "
                        + "FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT JSON_PARSE(doc.raw::varchar).a FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field((floci_internal.super_field(doc, 'a')), 'b') FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT (doc.a).b FROM events", EVENTS));
    }

    @Test
    void handlesTimestampWithPrecisionAndSkipsArrayCasts() {
        assertEquals(
                "SELECT (floci_internal.super_to_timestamptz("
                        + "floci_internal.super_field(doc, 'ts')))::timestamp(3) with time zone FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT doc.ts::timestamp(3) with time zone FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'a')::text[] FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a::text[] FROM events", EVENTS));
    }

    @Test
    void rewritesWithDmlInsertValuesDeleteUsingAndDistinctOn() {
        assertEquals(
                "WITH c AS (SELECT doc FROM events) "
                        + "UPDATE events SET x = floci_internal.super_to_int4(floci_internal.super_field(c.doc, 'a')) "
                        + "FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT doc FROM events) UPDATE events SET x = c.doc.a::int FROM c", EVENTS));

        assertEquals(
                "DELETE FROM events USING orders o "
                        + "WHERE floci_internal.super_to_int4(floci_internal.super_field(events.doc, 'oid')) = o.id",
                RedshiftSuperSqlRewriter.rewrite(
                        "DELETE FROM events USING orders o WHERE events.doc.oid::int = o.id", EVENTS));

        assertEquals(
                "INSERT INTO events VALUES (1, floci_internal.super_to_int4("
                        + "floci_internal.super_field(JSON_PARSE('{\"a\":1}'), 'a')))",
                RedshiftSuperSqlRewriter.rewrite(
                        "INSERT INTO events VALUES (1, JSON_PARSE('{\"a\":1}').a::int)", EVENTS));

        assertEquals(
                "WITH c AS (SELECT DISTINCT ON (id) doc FROM events) "
                        + "SELECT floci_internal.super_field(doc, 'a') FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT DISTINCT ON (id) doc FROM events) SELECT doc.a FROM c", EVENTS));
    }

    @Test
    void buildsCatalogLookupSqlForMixedCaseAndPgTemp() {
        String sql = SuperCatalogLookup.buildLookupSql(Set.of(
                new TableRef(null, "events"),
                new TableRef("MySchema", "MyEvents"),
                new TableRef("pg_temp", "tmp_events")));
        assertTrue(sql.contains("c.relname IN ('events')"));
        assertTrue(sql.contains("('MySchema', 'MyEvents')"));
        assertTrue(sql.contains("SELECT 'pg_temp', c.relname, a.attname"));
        assertTrue(sql.contains("n.nspname LIKE 'pg_temp_%'"));
    }
}

package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.SuperColumnResolver;
import io.floci.aws.services.redshift.proxy.RedshiftSuperSqlRewriter.TableRef;
import org.junit.jupiter.api.Test;

import java.util.List;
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
                "SELECT floci_internal.super_field(doc, 'a') AS \"a\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field("
                        + "floci_internal.super_subscript("
                        + "floci_internal.super_field(doc, 'a'), 0), 'b') AS \"b\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a[0].b FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field("
                        + "floci_internal.super_subscript("
                        + "floci_internal.super_field(t.doc, 'a'), 0), 'b') AS \"b\" FROM events t",
                RedshiftSuperSqlRewriter.rewrite("SELECT t.doc.a[0].b FROM events t", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(myschema.events.doc, 'a') AS \"a\" FROM myschema.events",
                RedshiftSuperSqlRewriter.rewrite("SELECT myschema.events.doc.a FROM myschema.events", EVENTS));
    }

    @Test
    void rewritesBracketStringMixedCaseAndDynamicSubscript() {
        assertEquals(
                "SELECT floci_internal.super_subscript(doc, 'k') AS \"doc\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc['k'] FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'MixedCase') AS \"MixedCase\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.\"MixedCase\" FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'mixedcase') AS \"mixedcase\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.MixedCase FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_subscript(doc, i + 1) AS \"doc\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc[i + 1] FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_subscript("
                        + "floci_internal.super_field(doc, 'arr'), "
                        + "floci_internal.super_to_int4(floci_internal.super_field(doc, 'idx'))) AS \"arr\" FROM events",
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
                "SELECT doc.id, floci_internal.super_to_int4(floci_internal.super_field(doc.doc, 'a')) AS \"a\" FROM doc",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.id, doc.doc.a::int FROM doc", EVENTS));
    }

    @Test
    void rewritesAcrossClausesAndDml() {
        String sql = "SELECT floci_internal.super_field(e.doc, 'k') AS \"k\" "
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
                        + "SELECT floci_internal.super_field(d, 'a') AS \"a\" FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT doc AS d FROM events) SELECT d.a FROM c", EVENTS));

        assertEquals(
                "WITH c AS (SELECT * FROM events) "
                        + "SELECT floci_internal.super_field(doc, 'a') AS \"a\" FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT * FROM events) SELECT doc.a FROM c", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(sub.doc, 'a') AS \"a\" FROM (SELECT doc FROM events) sub",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT sub.doc.a FROM (SELECT doc FROM events) sub", EVENTS));

        assertEquals(
                "SELECT 1 FROM events a WHERE EXISTS "
                        + "(SELECT 1 FROM orders b WHERE b.id = floci_internal.super_to_int4(floci_internal.super_field(a.doc, 'id')))",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT 1 FROM events a WHERE EXISTS "
                                + "(SELECT 1 FROM orders b WHERE b.id = a.doc.id::int)", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'a') AS \"a\" FROM events "
                        + "UNION ALL SELECT floci_internal.super_field(meta, 'b') AS \"b\" FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT doc.a FROM events UNION ALL SELECT meta.b FROM events", EVENTS));
    }

    @Test
    void rewritesInlineJsonParseAndParenthesizedSuperCast() {
        assertEquals(
                "SELECT floci_internal.super_subscript("
                        + "floci_internal.super_field(JSON_PARSE('{\"a\":[1,2]}'), 'a'), 1) AS \"a\"",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT JSON_PARSE('{\"a\":[1,2]}').a[1]", SuperColumnResolver.EMPTY));

        assertEquals(
                "SELECT floci_internal.super_field(('{\"a\":1}'::super), 'a') AS \"a\"",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT ('{\"a\":1}'::super).a", SuperColumnResolver.EMPTY));
    }

    @Test
    void rewritesLaxCastsAndLeavesSuperCastUntouched() {
        assertEquals(
                "SELECT floci_internal.super_to_text(floci_internal.super_field(doc, 'name')) AS \"name\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.name::varchar FROM events", EVENTS));

        assertEquals(
                "SELECT (floci_internal.super_to_text(floci_internal.super_field(doc, 'name')))::varchar(20) AS \"name\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.name::varchar(20) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int4(floci_internal.super_field(doc, 'n')) AS \"n\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::int FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int8(floci_internal.super_field(doc, 'n')) AS \"n\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::bigint FROM events", EVENTS));

        assertEquals(
                "SELECT (floci_internal.super_to_numeric(floci_internal.super_field(doc, 'p'), 10, 2))::numeric(10,2) AS \"p\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.p::numeric(10,2) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_bool(floci_internal.super_field(doc, 'b')) AS \"b\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.b::boolean FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int4(floci_internal.super_field(doc, 'n')) AS \"n\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT CAST(doc.n AS integer) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_text(doc) AS \"doc\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc::varchar FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'a')::super AS \"a\" FROM events",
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
                "SELECT floci_internal.super_field(doc, 'order') AS \"order\", "
                        + "floci_internal.super_field(doc, 'from') AS \"from\", "
                        + "floci_internal.super_field(doc, 'where') AS \"where\" FROM events",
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
                        + "AS \"a\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT JSON_PARSE(doc.raw::varchar).a FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field((floci_internal.super_field(doc, 'a')), 'b') AS \"b\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT (doc.a).b FROM events", EVENTS));
    }

    @Test
    void handlesTimestampWithPrecisionAndSkipsArrayCasts() {
        assertEquals(
                "SELECT (floci_internal.super_to_timestamptz("
                        + "floci_internal.super_field(doc, 'ts')))::timestamp(3) with time zone AS \"ts\" FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT doc.ts::timestamp(3) with time zone FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, 'a')::text[] AS \"a\" FROM events",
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
                        + "SELECT floci_internal.super_field(doc, 'a') AS \"a\" FROM c",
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
        assertTrue(sql.contains("ORDER BY s.nspname, s.relname, s.attnum"));
    }

    @Test
    void coversReviewFindingsForNumericParenthesesCteAliasesAndQualifiers() {
        // #5: numeric(p,s) passes precision and scale to super_to_numeric
        assertEquals(
                "SELECT (floci_internal.super_to_numeric(floci_internal.super_field(doc, 'n'), 2, 0))"
                        + "::numeric(2,0) AS \"n\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::numeric(2,0) FROM events", EVENTS));

        // #7: parenthesized expression followed directly by postfix lax cast
        assertEquals(
                "SELECT floci_internal.super_to_text((floci_internal.super_field(doc, 'a'))) AS \"a\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT (doc.a)::varchar FROM events", EVENTS));

        // #8: case-sensitive quoted aliases
        RedshiftSuperSqlRewriter.SuperColumnResolver quotedResolver = (schema, table) ->
                "events".equals(table) ? Set.of("doc") : Set.of();
        assertEquals(
                "SELECT floci_internal.super_to_text(floci_internal.super_field(\"e\".doc, 'a')) AS \"a\", "
                        + "\"E\".doc::varchar FROM events \"e\" JOIN other \"E\" ON \"e\".id = \"E\".id",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT \"e\".doc.a::varchar, \"E\".doc::varchar "
                                + "FROM events \"e\" JOIN other \"E\" ON \"e\".id = \"E\".id",
                        quotedResolver));

        // #10: non-recursive CTE does not shadow base table of the same name
        assertEquals(
                Set.of(new TableRef(null, "events")),
                RedshiftSuperSqlRewriter.extractTableReferences(
                        "WITH events AS (SELECT doc.a AS a FROM events) SELECT a FROM events"));
        assertEquals(
                "WITH events AS (SELECT floci_internal.super_field(doc, 'a') AS a FROM events) SELECT a FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH events AS (SELECT doc.a AS a FROM events) SELECT a FROM events", EVENTS));

        // #11: alias column list renames derived SUPER column
        assertEquals(
                "SELECT floci_internal.super_field(sub.payload, 'a') AS \"a\" "
                        + "FROM (SELECT doc FROM events) AS sub(payload)",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT sub.payload.a FROM (SELECT doc FROM events) AS sub(payload)", EVENTS));

        // #12: multi-statement batch creating temp table before querying it
        assertTrue(RedshiftSuperSqlRewriter.mightContainSuperNavigation(
                "CREATE TEMP TABLE tmp_batch (id INT, doc SUPER); SELECT doc.k::varchar FROM tmp_batch"));
        assertEquals(
                "CREATE TEMP TABLE tmp_batch (id INT, doc SUPER); "
                        + "SELECT floci_internal.super_to_text(floci_internal.super_field(doc, 'k')) "
                        + "AS \"k\" FROM tmp_batch",
                RedshiftSuperSqlRewriter.rewrite(
                        "CREATE TEMP TABLE tmp_batch (id INT, doc SUPER); SELECT doc.k::varchar FROM tmp_batch",
                        RedshiftSuperSqlRewriter.SuperColumnResolver.EMPTY));

        // #15: schema.table without navigation skips catalog probe
        assertEquals(false, RedshiftSuperSqlRewriter.mightContainSuperNavigation("SELECT * FROM public.events"));

        // #16: backslash escaping in generated SQL string literals
        assertEquals("E'a\\\\b''c'", SuperCatalogLookup.sqlLiteral("a\\b'c"));

        // #18: pg_catalog.json_parse replaces qualifier too
        assertEquals(
                "SELECT floci_internal.super_field(pg_catalog.json_parse('{\"a\":1}'), 'a') AS \"a\" FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT pg_catalog.json_parse('{\"a\":1}').a FROM events", EVENTS));

        // Live Docker bug 1: WITH TIME ZONE does not swallow FROM clause in extractTableReferences
        assertEquals(
                Set.of(new TableRef(null, "events")),
                RedshiftSuperSqlRewriter.extractTableReferences(
                        "SELECT doc.ts::timestamp(3) with time zone FROM events"));

        // Live Docker bug 2: WITH c(id, payload) AS (SELECT * FROM events) remaps SUPER column by position
        SuperColumnResolver orderedEvents = new SuperColumnResolver() {
            @Override
            public Set<String> superColumns(String schema, String table) {
                return "events".equals(table) ? Set.of("doc") : Set.of();
            }

            @Override
            public List<String> allColumns(String schema, String table) {
                return "events".equals(table) ? List.of("id", "doc") : List.of();
            }
        };
        assertEquals(
                "WITH c(id, payload) AS (SELECT * FROM events) "
                        + "SELECT floci_internal.super_to_text(floci_internal.super_field(payload, 'k')) "
                        + "AS \"k\" FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c(id, payload) AS (SELECT * FROM events) SELECT payload.k::varchar FROM c",
                        orderedEvents));
    }
}

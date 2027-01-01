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
                "SELECT floci_internal.super_field(doc, E'a') AS a FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field("
                        + "floci_internal.super_subscript("
                        + "floci_internal.super_field(doc, E'a'), 0), E'b') AS b FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a[0].b FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field("
                        + "floci_internal.super_subscript("
                        + "floci_internal.super_field(t.doc, E'a'), 0), E'b') AS b FROM events t",
                RedshiftSuperSqlRewriter.rewrite("SELECT t.doc.a[0].b FROM events t", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(myschema.events.doc, E'a') AS a FROM myschema.events",
                RedshiftSuperSqlRewriter.rewrite("SELECT myschema.events.doc.a FROM myschema.events", EVENTS));
    }

    @Test
    void rewritesBracketStringMixedCaseAndDynamicSubscript() {
        assertEquals(
                "SELECT floci_internal.super_subscript(doc, 'k') AS doc FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc['k'] FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, E'MixedCase') AS \"MixedCase\" FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.\"MixedCase\" FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, E'mixedcase') AS MixedCase FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.MixedCase FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_subscript(doc, i + 1) AS doc FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc[i + 1] FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_subscript("
                        + "floci_internal.super_field(doc, E'arr'), "
                        + "floci_internal.super_to_int4(floci_internal.super_field(doc, E'idx'))) AS arr FROM events",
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
                "SELECT doc.id, floci_internal.super_to_int4(floci_internal.super_field(doc.doc, E'a')) AS a FROM doc",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.id, doc.doc.a::int FROM doc", EVENTS));
    }

    @Test
    void rewritesAcrossClausesAndDml() {
        String sql = "SELECT floci_internal.super_field(e.doc, E'k') AS k "
                + "FROM events e JOIN orders o ON o.id = floci_internal.super_to_int4(floci_internal.super_field(e.doc, E'oid')) "
                + "WHERE floci_internal.super_to_text(floci_internal.super_field(e.doc, E'status')) = 'ok' "
                + "GROUP BY floci_internal.super_to_text(floci_internal.super_field(e.doc, E'k')) "
                + "HAVING COUNT(*) > 1 "
                + "ORDER BY floci_internal.super_to_text(floci_internal.super_field(e.doc, E'k'))";
        String input = "SELECT e.doc.k "
                + "FROM events e JOIN orders o ON o.id = e.doc.oid::int "
                + "WHERE e.doc.status::varchar = 'ok' "
                + "GROUP BY e.doc.k::varchar "
                + "HAVING COUNT(*) > 1 "
                + "ORDER BY e.doc.k::varchar";
        assertEquals(sql, RedshiftSuperSqlRewriter.rewrite(input, EVENTS));

        assertEquals(
                "UPDATE events SET status = floci_internal.super_to_text(floci_internal.super_field(doc, E's')) "
                        + "WHERE floci_internal.super_to_int4(floci_internal.super_field(doc, E'id')) = 1",
                RedshiftSuperSqlRewriter.rewrite(
                        "UPDATE events SET status = doc.s::varchar WHERE doc.id::int = 1", EVENTS));
    }

    @Test
    void propagatesSuperThroughCteDerivedTableStarCorrelatedAndUnion() {
        assertEquals(
                "WITH c AS (SELECT doc AS d FROM events) "
                        + "SELECT floci_internal.super_field(d, E'a') AS a FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT doc AS d FROM events) SELECT d.a FROM c", EVENTS));

        assertEquals(
                "WITH c AS (SELECT * FROM events) "
                        + "SELECT floci_internal.super_field(doc, E'a') AS a FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT * FROM events) SELECT doc.a FROM c", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(sub.doc, E'a') AS a FROM (SELECT doc FROM events) sub",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT sub.doc.a FROM (SELECT doc FROM events) sub", EVENTS));

        assertEquals(
                "SELECT 1 FROM events a WHERE EXISTS "
                        + "(SELECT 1 FROM orders b WHERE b.id = floci_internal.super_to_int4(floci_internal.super_field(a.doc, E'id')))",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT 1 FROM events a WHERE EXISTS "
                                + "(SELECT 1 FROM orders b WHERE b.id = a.doc.id::int)", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, E'a') AS a FROM events "
                        + "UNION ALL SELECT floci_internal.super_field(meta, E'b') AS b FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT doc.a FROM events UNION ALL SELECT meta.b FROM events", EVENTS));
    }

    @Test
    void rewritesInlineJsonParseAndParenthesizedSuperCast() {
        assertEquals(
                "SELECT floci_internal.super_subscript("
                        + "floci_internal.super_field(JSON_PARSE('{\"a\":[1,2]}'), E'a'), 1) AS a",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT JSON_PARSE('{\"a\":[1,2]}').a[1]", SuperColumnResolver.EMPTY));

        assertEquals(
                "SELECT floci_internal.super_field(('{\"a\":1}'::super), E'a') AS a",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT ('{\"a\":1}'::super).a", SuperColumnResolver.EMPTY));
    }

    @Test
    void rewritesLaxCastsAndLeavesSuperCastUntouched() {
        assertEquals(
                "SELECT floci_internal.super_to_text(floci_internal.super_field(doc, E'name')) AS name FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.name::varchar FROM events", EVENTS));

        assertEquals(
                "SELECT (floci_internal.super_to_text(floci_internal.super_field(doc, E'name')))::varchar(20) AS name FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.name::varchar(20) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int4(floci_internal.super_field(doc, E'n')) AS n FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::int FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int8(floci_internal.super_field(doc, E'n')) AS n FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::bigint FROM events", EVENTS));

        assertEquals(
                "SELECT (floci_internal.super_to_numeric(floci_internal.super_field(doc, E'p'), 10, 2))::numeric(10,2) AS p FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.p::numeric(10,2) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_bool(floci_internal.super_field(doc, E'b')) AS b FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.b::boolean FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_int4(floci_internal.super_field(doc, E'n')) AS n FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT CAST(doc.n AS integer) FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_to_text(doc) AS doc FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc::varchar FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, E'a')::super AS a FROM events",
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
                "SELECT floci_internal.super_field(doc, E'order') AS order, "
                        + "floci_internal.super_field(doc, E'from') AS from, "
                        + "floci_internal.super_field(doc, E'where') AS where FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.order, doc.from, doc.where FROM events", EVENTS));

        Set<TableRef> refs = RedshiftSuperSqlRewriter.extractTableReferences(
                "SELECT doc.from, doc.order FROM events");
        assertEquals(Set.of(new TableRef(null, "events")), refs);
    }

    @Test
    void rewritesNestedExpressionsInsideJsonParseAndParentheses() {
        assertEquals(
                "SELECT floci_internal.super_field("
                        + "JSON_PARSE(floci_internal.super_to_text(floci_internal.super_field(doc, E'raw'))), E'a') "
                        + "AS a FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT JSON_PARSE(doc.raw::varchar).a FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field((floci_internal.super_field(doc, E'a')), E'b') AS b FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT (doc.a).b FROM events", EVENTS));
    }

    @Test
    void handlesTimestampWithPrecisionAndSkipsArrayCasts() {
        assertEquals(
                "SELECT (floci_internal.super_to_timestamptz("
                        + "floci_internal.super_field(doc, E'ts')))::timestamp(3) with time zone AS ts FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT doc.ts::timestamp(3) with time zone FROM events", EVENTS));

        assertEquals(
                "SELECT floci_internal.super_field(doc, E'a')::text[] AS a FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.a::text[] FROM events", EVENTS));
    }

    @Test
    void rewritesWithDmlInsertValuesDeleteUsingAndDistinctOn() {
        assertEquals(
                "WITH c AS (SELECT doc FROM events) "
                        + "UPDATE events SET x = floci_internal.super_to_int4(floci_internal.super_field(c.doc, E'a')) "
                        + "FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT doc FROM events) UPDATE events SET x = c.doc.a::int FROM c", EVENTS));

        assertEquals(
                "DELETE FROM events USING orders o "
                        + "WHERE floci_internal.super_to_int4(floci_internal.super_field(events.doc, E'oid')) = o.id",
                RedshiftSuperSqlRewriter.rewrite(
                        "DELETE FROM events USING orders o WHERE events.doc.oid::int = o.id", EVENTS));

        assertEquals(
                "INSERT INTO events VALUES (1, floci_internal.super_to_int4("
                        + "floci_internal.super_field(JSON_PARSE('{\"a\":1}'), E'a')))",
                RedshiftSuperSqlRewriter.rewrite(
                        "INSERT INTO events VALUES (1, JSON_PARSE('{\"a\":1}').a::int)", EVENTS));

        assertEquals(
                "WITH c AS (SELECT DISTINCT ON (id) doc FROM events) "
                        + "SELECT floci_internal.super_field(doc, E'a') AS a FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c AS (SELECT DISTINCT ON (id) doc FROM events) SELECT doc.a FROM c", EVENTS));
    }

    @Test
    void buildsCatalogLookupSqlForMixedCaseAndPgTemp() {
        String sql = SuperCatalogLookup.buildLookupSql(Set.of(
                new TableRef(null, "events"),
                new TableRef("MySchema", "MyEvents"),
                new TableRef("pg_temp", "tmp_events")));
        assertTrue(sql.contains("c.relname IN (E'events')"));
        assertTrue(sql.contains("(E'MySchema', E'MyEvents')"));
        assertTrue(sql.contains("SELECT 'pg_temp', c.relname, a.attname"));
        assertTrue(sql.contains("n.nspname LIKE 'pg_temp_%'"));
        assertTrue(sql.contains("ORDER BY s.nspname, s.relname, s.attnum"));
    }

    @Test
    void passesPrecisionAndScaleToNumericHelper() {
        assertEquals(
                "SELECT (floci_internal.super_to_numeric(floci_internal.super_field(doc, E'n'), 2, 0))"
                        + "::numeric(2,0) AS n FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.n::numeric(2,0) FROM events", EVENTS));
    }

    @Test
    void rewritesParenthesizedPostfixLaxCast() {
        assertEquals(
                "SELECT floci_internal.super_to_text((floci_internal.super_field(doc, E'a'))) AS a FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT (doc.a)::varchar FROM events", EVENTS));
    }

    @Test
    void preservesCaseForQuotedAliases() {
        RedshiftSuperSqlRewriter.SuperColumnResolver quotedResolver = (schema, table) ->
                "events".equals(table) ? Set.of("doc") : Set.of();
        assertEquals(
                "SELECT floci_internal.super_to_text(floci_internal.super_field(\"e\".doc, E'a')) AS a, "
                        + "\"E\".doc::varchar FROM events \"e\" JOIN other \"E\" ON \"e\".id = \"E\".id",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT \"e\".doc.a::varchar, \"E\".doc::varchar "
                                + "FROM events \"e\" JOIN other \"E\" ON \"e\".id = \"E\".id",
                        quotedResolver));
    }

    @Test
    void doesNotShadowBaseTableInNonRecursiveCte() {
        assertEquals(
                Set.of(new TableRef(null, "events")),
                RedshiftSuperSqlRewriter.extractTableReferences(
                        "WITH events AS (SELECT doc.a AS a FROM events) SELECT a FROM events"));
        assertEquals(
                "WITH events AS (SELECT floci_internal.super_field(doc, E'a') AS a FROM events) SELECT a FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH events AS (SELECT doc.a AS a FROM events) SELECT a FROM events", EVENTS));
    }

    @Test
    void remapsSuperColumnsForDerivedAndCteColumnLists() {
        assertEquals(
                "SELECT floci_internal.super_field(sub.payload, E'a') AS a "
                        + "FROM (SELECT doc FROM events) AS sub(payload)",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT sub.payload.a FROM (SELECT doc FROM events) AS sub(payload)", EVENTS));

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
                        + "SELECT floci_internal.super_to_text(floci_internal.super_field(payload, E'k')) "
                        + "AS k FROM c",
                RedshiftSuperSqlRewriter.rewrite(
                        "WITH c(id, payload) AS (SELECT * FROM events) SELECT payload.k::varchar FROM c",
                        orderedEvents));
    }

    @Test
    void tracksTablesCreatedEarlierInMultiStatementBatch() {
        assertTrue(RedshiftSuperSqlRewriter.mightContainSuperNavigation(
                "CREATE TEMP TABLE tmp_batch (id INT, doc SUPER); SELECT doc.k::varchar FROM tmp_batch"));
        assertEquals(
                "CREATE TEMP TABLE tmp_batch (id INT, doc SUPER); "
                        + "SELECT floci_internal.super_to_text(floci_internal.super_field(doc, E'k')) "
                        + "AS k FROM tmp_batch",
                RedshiftSuperSqlRewriter.rewrite(
                        "CREATE TEMP TABLE tmp_batch (id INT, doc SUPER); SELECT doc.k::varchar FROM tmp_batch",
                        RedshiftSuperSqlRewriter.SuperColumnResolver.EMPTY));
    }

    @Test
    void skipsCatalogLookupForPlainSchemaQualifiedTable() {
        assertFalse(RedshiftSuperSqlRewriter.mightContainSuperNavigation("SELECT * FROM public.events"));
    }

    @Test
    void rewritesCatalogQualifiedJsonParse() {
        assertEquals(
                "SELECT floci_internal.super_field(pg_catalog.json_parse('{\"a\":1}'), E'a') AS a FROM events",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT pg_catalog.json_parse('{\"a\":1}').a FROM events", EVENTS));
    }

    @Test
    void extractsTableReferencesPastWithTimeZone() {
        assertEquals(
                Set.of(new TableRef(null, "events")),
                RedshiftSuperSqlRewriter.extractTableReferences(
                        "SELECT doc.ts::timestamp(3) with time zone FROM events"));
    }

    @Test
    void preservesColumnNamesForMultiWordCastTypes() {
        assertEquals(
                "SELECT floci_internal.super_to_float8(floci_internal.super_field(doc, E'price')) AS price "
                        + "FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.price::double precision FROM events", EVENTS));
        assertEquals(
                "SELECT floci_internal.super_to_text(floci_internal.super_field(doc, E'name')) AS name "
                        + "FROM events",
                RedshiftSuperSqlRewriter.rewrite("SELECT doc.name::character varying FROM events", EVENTS));
    }

    private static final SuperColumnResolver ORDERS = new SuperColumnResolver() {
        @Override
        public Set<String> superColumns(String schema, String table) {
            return "orders".equals(table) ? Set.of("items") : Set.of();
        }

        @Override
        public List<String> allColumns(String schema, String table) {
            return switch (table) {
                case "orders" -> List.of("id", "items");
                case "products" -> List.of("sku");
                default -> List.of();
            };
        }
    };

    private static void assertRewritten(String expected, String sql) {
        assertEquals(expected, RedshiftSuperSqlRewriter.rewrite(sql, ORDERS));
    }

    @Test
    void unnestsSuperArrayInFrom() {
        assertRewritten(
                "SELECT o.id, floci_internal.super_field(i.i, E'sku') AS sku "
                        + "FROM orders o, floci_internal.super_unnest(o.items) AS i(i)",
                "SELECT o.id, i.sku FROM orders o, o.items i");
        assertRewritten(
                "SELECT i FROM orders, floci_internal.super_unnest(orders.items) AS i(i)",
                "SELECT i FROM orders, orders.items AS i");
        assertRewritten(
                "SELECT i FROM app.orders, floci_internal.super_unnest(app.orders.items) AS i(i)",
                "SELECT i FROM app.orders, app.orders.items i");
        assertRewritten(
                "SELECT \"It\" FROM orders o, floci_internal.super_unnest(o.items) AS \"It\"(\"It\")",
                "SELECT \"It\" FROM orders o, o.items \"It\"");
    }

    @Test
    void unnestsNavigatedPathAndKeepsFollowingFromItems() {
        String sql = "SELECT s, p.sku FROM orders o, o.items[0].subs.list s AT n, products p";
        assertRewritten(
                "SELECT s, p.sku FROM orders o, floci_internal.super_unnest_at(floci_internal.super_field("
                        + "floci_internal.super_field(floci_internal.super_subscript(o.items, 0), E'subs'), "
                        + "E'list')) AS s(s, n), products p",
                sql);
        assertTrue(RedshiftSuperSqlRewriter.extractTableReferences(sql).contains(new TableRef(null, "products")));
    }

    @Test
    void unnestsWithZeroBasedIndexAlias() {
        assertRewritten(
                "SELECT i, idx FROM orders o, floci_internal.super_unnest_at(o.items) AS i(i, idx) ORDER BY idx",
                "SELECT i, idx FROM orders o, o.items AS i AT idx ORDER BY idx");
    }

    @Test
    void unnestsElementsOfAnEarlierUnnest() {
        assertRewritten(
                "SELECT floci_internal.super_to_int4(t.t) AS t FROM orders o, "
                        + "floci_internal.super_unnest(o.items) AS i(i), "
                        + "floci_internal.super_unnest(floci_internal.super_field(i.i, E'tags')) AS t(t)",
                "SELECT t::int FROM orders o, o.items i, i.tags t");
        assertRewritten(
                "SELECT \"array\" AS array, element FROM orders f, "
                        + "floci_internal.super_unnest(f.items) AS \"array\"(\"array\"), "
                        + "floci_internal.super_unnest(\"array\".\"array\") AS element(element)",
                "SELECT array, element FROM orders f, f.items AS array, array AS element");
    }

    @Test
    void navigatesAndCastsElementInEveryClause() {
        assertRewritten(
                "SELECT count(*) FROM orders o, floci_internal.super_unnest(o.items) AS i(i) "
                        + "WHERE floci_internal.super_to_int4(floci_internal.super_field(i.i, E'i')) > 1 "
                        + "GROUP BY floci_internal.super_to_text(floci_internal.super_subscript(i.i, 0))",
                "SELECT count(*) FROM orders o, o.items i WHERE i.i::int > 1 GROUP BY CAST(i[0] AS varchar)");
    }

    @Test
    void unnestsInJoinsAndAddsOmittedCondition() {
        assertRewritten(
                "SELECT i FROM orders o LEFT JOIN floci_internal.super_unnest(o.items) AS i(i) ON true",
                "SELECT i FROM orders o LEFT JOIN o.items i ON true");
        assertRewritten(
                "SELECT i FROM orders o LEFT JOIN floci_internal.super_unnest(o.items) AS i(i) ON TRUE WHERE o.id = 1",
                "SELECT i FROM orders o LEFT JOIN o.items i WHERE o.id = 1");
        assertRewritten(
                "SELECT i FROM orders o CROSS JOIN floci_internal.super_unnest(o.items) AS i(i)",
                "SELECT i FROM orders o CROSS JOIN o.items i");
    }

    @Test
    void unnestsInCorrelatedSubqueryAndDerivedTable() {
        assertRewritten(
                "SELECT (SELECT count(*) FROM floci_internal.super_unnest(o.items) AS i(i)) FROM orders o",
                "SELECT (SELECT count(*) FROM o.items i) FROM orders o");
        assertRewritten(
                "WITH c AS (SELECT i AS item FROM orders o, floci_internal.super_unnest(o.items) AS i(i)) "
                        + "SELECT floci_internal.super_field(item, E'sku') AS sku FROM c",
                "WITH c AS (SELECT i AS item FROM orders o, o.items i) SELECT item.sku FROM c");
    }

    @Test
    void prefersTableOverOuterElementAliasInSubqueryFrom() {
        assertRewritten(
                "SELECT 1 FROM orders o, floci_internal.super_unnest(o.items) AS products(products) "
                        + "WHERE EXISTS (SELECT 1 FROM products p)",
                "SELECT 1 FROM orders o, o.items products WHERE EXISTS (SELECT 1 FROM products p)");
        assertRewritten(
                "SELECT 1 FROM orders o, floci_internal.super_unnest(o.items) AS i(i) "
                        + "WHERE EXISTS (SELECT 1 FROM floci_internal.super_unnest(i.i) AS p(p))",
                "SELECT 1 FROM orders o, o.items i WHERE EXISTS (SELECT 1 FROM i p)");
    }

    @Test
    void innerSubqueryColumnShadowsOuterElementAlias() {
        SuperColumnResolver resolver = new SuperColumnResolver() {
            @Override
            public Set<String> superColumns(String schema, String table) {
                return switch (table) {
                    case "orders" -> Set.of("items");
                    case "super_tags" -> Set.of("tag");
                    default -> Set.of();
                };
            }

            @Override
            public List<String> allColumns(String schema, String table) {
                return switch (table) {
                    case "orders" -> List.of("id", "items");
                    case "tags" -> List.of("tag");
                    case "super_tags" -> List.of("id", "tag");
                    default -> List.of();
                };
            }
        };

        assertEquals(
                "SELECT 1 FROM orders o, floci_internal.super_unnest(o.items) AS tag(tag) "
                        + "WHERE EXISTS (SELECT 1 FROM tags WHERE tag::varchar = 'x')",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT 1 FROM orders o, o.items AS tag WHERE EXISTS (SELECT 1 FROM tags WHERE tag::varchar = 'x')",
                        resolver));
        assertEquals(
                "SELECT 1 FROM orders o, floci_internal.super_unnest(o.items) AS tag(tag) "
                        + "WHERE EXISTS (SELECT 1 FROM tags WHERE tag = floci_internal.super_to_text("
                        + "floci_internal.super_field(tag.tag, E'sku')))",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT 1 FROM orders o, o.items AS tag WHERE EXISTS "
                                + "(SELECT 1 FROM tags WHERE tag = tag.sku::varchar)",
                        resolver));
        assertEquals(
                "SELECT 1 FROM orders o, floci_internal.super_unnest(o.items) AS tag(tag) "
                        + "WHERE EXISTS (SELECT 1 FROM super_tags WHERE "
                        + "floci_internal.super_to_text(floci_internal.super_field(tag, E'x')) = 'a' "
                        + "AND floci_internal.super_to_text(tag) = 'b')",
                RedshiftSuperSqlRewriter.rewrite(
                        "SELECT 1 FROM orders o, o.items AS tag WHERE EXISTS "
                                + "(SELECT 1 FROM super_tags WHERE tag.x::varchar = 'a' AND tag::varchar = 'b')",
                        resolver));
    }

    @Test
    void preservesSuperElementAcrossMultiColumnDerivedTableAliases() {
        assertRewritten(
                "SELECT floci_internal.super_field(d.x, E'sku') AS sku FROM "
                        + "(SELECT i, idx FROM orders o, floci_internal.super_unnest_at(o.items) AS i(i, idx)) d(x, y)",
                "SELECT d.x.sku FROM (SELECT i, idx FROM orders o, o.items i AT idx) d(x, y)");
        assertRewritten(
                "SELECT floci_internal.super_field(d.x, E'sku') AS sku FROM "
                        + "(SELECT idx, i FROM orders o, floci_internal.super_unnest_at(o.items) AS i(i, idx)) d(y, x)",
                "SELECT d.x.sku FROM (SELECT idx, i FROM orders o, o.items i AT idx) d(y, x)");
    }

    @Test
    void leavesTablesAndUnaliasedOrNonSuperPathsInFromUntouched() {
        for (String sql : List.of(
                "SELECT p.sku FROM orders o, app.products p",
                "SELECT o.id FROM orders o, o.id i",
                "SELECT o.id FROM orders o, o.items")) {
            assertRewritten(sql, sql);
        }
        assertFalse(RedshiftSuperSqlRewriter.mightContainSuperNavigation(
                "SELECT * FROM public.orders JOIN public.products USING (id)"));
    }
}

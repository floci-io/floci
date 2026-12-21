package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.services.redshift.spectrum.ExternalReferenceScanner.Reference;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

class ExternalReferenceScannerTest {
    private static final Set<String> SCHEMAS = Set.of("analytics", "Mixed");

    @Test
    void aStringThatLooksLikePunctuationDoesNotEndTheTableContext() {
        for (String text : new String[] {";", "(", ")", ","}) {
            assertThat(text, ExternalReferenceScanner.scan(
                    "SELECT e.id FROM (SELECT '" + text + "') s, analytics.events e", SCHEMAS),
                    contains(new Reference("analytics", "events")));
        }
    }

    @Test
    void findsQualifiedReferencesAndIgnoresOtherSchemas() {
        assertThat(ExternalReferenceScanner.scan("SELECT * FROM analytics.events e JOIN public.users u ON true", SCHEMAS),
                contains(new Reference("analytics", "events")));
    }

    @Test
    void keepsQuotedCaseAndSupportsDatabaseQualifiedNames() {
        assertThat(ExternalReferenceScanner.scan("SELECT * FROM dev.analytics.events, \"Mixed\".\"Order\"", SCHEMAS),
                contains(new Reference("analytics", "events"), new Reference("Mixed", "Order")));
    }

    @Test
    void findsQualifiedReferencesWithWhitespaceOrCommentsAroundDots() {
        assertThat(ExternalReferenceScanner.scan(
                "SELECT * FROM analytics /* schema */ .\n events", SCHEMAS),
                contains(new Reference("analytics", "events")));
    }

    @Test
    void ignoresStringsAndComments() {
        assertThat(ExternalReferenceScanner.scan("SELECT 'analytics.events' -- analytics.other\n /* analytics.x */", SCHEMAS), empty());
    }

    @Test
    void detectsOnlyWritesTargetingExternalTables() {
        assertThat(ExternalReferenceScanner.writeTarget("INSERT INTO analytics.events VALUES (1)", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget("INSERT INTO native_copy SELECT * FROM analytics.events", SCHEMAS), equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget("WITH values_to_write AS (SELECT 1) UPDATE analytics.events SET id = 2", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
    }

    @Test
    void doesNotTreatColumnQualifiersOrTableAliasesAsTableReferences() {
        assertThat(ExternalReferenceScanner.scan("SELECT analytics.id FROM public.owners AS analytics", SCHEMAS), empty());
        assertThat(ExternalReferenceScanner.scan("SELECT * FROM public.owners analytics WHERE analytics.id = 1", SCHEMAS), empty());
        assertThat(ExternalReferenceScanner.scan(
                "SELECT * FROM public.owners o JOIN public.teams t ON t.id = analytics.id", SCHEMAS), empty());
    }

    @Test
    void findsCommaJoinedAndSubqueryReferencesAndRestoresContextAfterTheSubquery() {
        assertThat(ExternalReferenceScanner.scan("SELECT * FROM public.a, analytics.events", SCHEMAS),
                contains(new Reference("analytics", "events")));
        assertThat(ExternalReferenceScanner.scan(
                "SELECT * FROM public.t WHERE id IN (SELECT id FROM analytics.events)", SCHEMAS),
                contains(new Reference("analytics", "events")));
        assertThat(ExternalReferenceScanner.scan(
                "SELECT * FROM public.t WHERE id IN (SELECT id FROM public.u) AND analytics.id = 1", SCHEMAS), empty());
    }

    @Test
    void checksEveryStatementOfABatchForWrites() {
        assertThat(ExternalReferenceScanner.writeTarget(
                "UPDATE public.owners SET x = 1; DELETE FROM analytics.events", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
    }

    @Test
    void detectsWritesInsideDataModifyingCtesTruncateAndMerge() {
        assertThat(ExternalReferenceScanner.writeTarget(
                "WITH gone AS (DELETE FROM analytics.events RETURNING id) SELECT * FROM gone", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget("TRUNCATE TABLE analytics.events", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget(
                "TRUNCATE TABLE public.local_table, analytics.events", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget("MERGE INTO ONLY analytics.events USING public.t ON true", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget(
                "MERGE INTO analytics.events USING public.t ON true WHEN MATCHED THEN DELETE", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
    }

    @Test
    void detectsDdlThatWouldChangeAnExternalTableBehindFlocisBack() {
        Optional<Reference> events = Optional.of(new Reference("analytics", "events"));
        assertThat(ExternalReferenceScanner.writeTarget("DROP TABLE public.a, analytics.events", SCHEMAS), equalTo(events));
        assertThat(ExternalReferenceScanner.writeTarget("SELECT 1; DROP TABLE IF EXISTS analytics.events", SCHEMAS), equalTo(events));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER TABLE analytics.events RENAME TO x", SCHEMAS), equalTo(events));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER TABLE IF EXISTS ONLY analytics.events ADD COLUMN c int", SCHEMAS), equalTo(events));
        assertThat(ExternalReferenceScanner.writeTarget("COPY analytics.events FROM 's3://b/k'", SCHEMAS), equalTo(events));
        assertThat(ExternalReferenceScanner.writeTarget("CREATE TABLE analytics.events (id int)", SCHEMAS), equalTo(events));
        assertThat(ExternalReferenceScanner.writeTarget("CREATE TEMP TABLE IF NOT EXISTS analytics.events (id int)", SCHEMAS), equalTo(events));
    }

    @Test
    void detectsDroppingAnExternalSchemaFromAList() {
        assertThat(ExternalReferenceScanner.writeTarget("DROP SCHEMA local_schema, analytics CASCADE", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", ""))));
    }

    @Test
    void detectsRenamingAnExternalSchemaOrRenamingOntoOne() {
        assertThat(ExternalReferenceScanner.writeTarget("ALTER SCHEMA analytics RENAME TO other", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", ""))));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER SCHEMA \"Mixed\" RENAME TO other", SCHEMAS),
                equalTo(Optional.of(new Reference("Mixed", ""))));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER SCHEMA local_schema RENAME TO analytics", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", ""))));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER SCHEMA local_schema RENAME TO other", SCHEMAS),
                equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER SCHEMA analytics OWNER TO admin", SCHEMAS),
                equalTo(Optional.empty()));
    }

    @Test
    void ddlOnNativeObjectsIsNotAnExternalWrite() {
        assertThat(ExternalReferenceScanner.writeTarget("DROP TABLE public.a, public.b", SCHEMAS), equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget("DROP SCHEMA local_schema", SCHEMAS), equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER TABLE public.t ADD COLUMN c int", SCHEMAS), equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget("CREATE TABLE public.t AS SELECT * FROM analytics.events", SCHEMAS), equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget("COPY public.t FROM 's3://b/k'", SCHEMAS), equalTo(Optional.empty()));
    }

    @Test
    void detectsNativeTablesRenamedOrMovedIntoAnExternalSchema() {
        assertThat(ExternalReferenceScanner.writeTarget("ALTER TABLE public.t RENAME TO analytics.events", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget("ALTER TABLE public.t SET SCHEMA analytics", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", ""))));
    }

    @Test
    void writesToNativeTablesAreNotExternalWrites() {
        assertThat(ExternalReferenceScanner.writeTarget("UPDATE public.owners SET x = 1", SCHEMAS), equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget(
                "INSERT INTO public.t VALUES (1) ON CONFLICT DO UPDATE SET x = 1", SCHEMAS), equalTo(Optional.empty()));
    }

    @Test
    void writeTargetSeesPastDollarQuotedBodiesAndEscapeStrings() {
        assertThat(ExternalReferenceScanner.writeTarget(
                "SELECT $$ it's $$; INSERT INTO analytics.events VALUES (1)", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget(
                "SELECT $tag$ it's $$ still inside $tag$; DELETE FROM analytics.events", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
        assertThat(ExternalReferenceScanner.writeTarget(
                "SELECT E'it\\'s'; INSERT INTO analytics.events VALUES (1)", SCHEMAS),
                equalTo(Optional.of(new Reference("analytics", "events"))));
    }

    @Test
    void ignoresReferencesInsideDollarQuotesAndNestedComments() {
        assertThat(ExternalReferenceScanner.scan("SELECT $$ FROM analytics.events $$", SCHEMAS), empty());
        assertThat(ExternalReferenceScanner.scan("SELECT 1 /* a /* FROM analytics.events */ FROM analytics.other */", SCHEMAS), empty());
    }

    @Test
    void positionalParametersAreNotDollarQuotes() {
        assertThat(ExternalReferenceScanner.scan("SELECT $1 FROM analytics.events WHERE id = $2", SCHEMAS),
                contains(new Reference("analytics", "events")));
    }

    @Test
    void detectsSelectIntoViewAndIndexTargets() {
        Optional<Reference> expected = Optional.of(new Reference("analytics", "events"));
        assertThat(ExternalReferenceScanner.writeTarget("SELECT * INTO analytics.events FROM public.t", SCHEMAS), equalTo(expected));
        assertThat(ExternalReferenceScanner.writeTarget("CREATE OR REPLACE VIEW analytics.events AS SELECT 1", SCHEMAS), equalTo(expected));
        assertThat(ExternalReferenceScanner.writeTarget("CREATE MATERIALIZED VIEW analytics.events AS SELECT 1", SCHEMAS), equalTo(expected));
        assertThat(ExternalReferenceScanner.writeTarget("CREATE UNIQUE INDEX i ON analytics.events (id)", SCHEMAS), equalTo(expected));
        assertThat(ExternalReferenceScanner.writeTarget("CREATE INDEX i ON public.t (id)", SCHEMAS), equalTo(Optional.empty()));
        assertThat(ExternalReferenceScanner.writeTarget("SELECT * INTO public.copy FROM analytics.events", SCHEMAS), equalTo(Optional.empty()));
    }

    @Test
    void fromInsideExpressionFunctionsIsNotATableList() {
        assertThat(ExternalReferenceScanner.scan("SELECT EXTRACT(year FROM analytics.ts) FROM public.t", SCHEMAS), empty());
        assertThat(ExternalReferenceScanner.scan("SELECT SUBSTRING(a FROM analytics.b), TRIM(BOTH 'x' FROM analytics.c) FROM public.t", SCHEMAS), empty());
        assertThat(ExternalReferenceScanner.scan("SELECT * FROM public.t WHERE a IS DISTINCT FROM analytics.b", SCHEMAS), empty());
    }

    @Test
    void tableListInsideExpressionFunctionStillCounts() {
        assertThat(ExternalReferenceScanner.scan(
                "SELECT EXTRACT(year FROM (SELECT max(ts) FROM analytics.events)) FROM public.t", SCHEMAS),
                contains(new Reference("analytics", "events")));
        assertThat(ExternalReferenceScanner.scan("SELECT EXTRACT(year FROM ts) FROM analytics.events", SCHEMAS),
                contains(new Reference("analytics", "events")));
    }

    @Test
    void findsReferencesPastNestedBlockComments() {
        assertThat(ExternalReferenceScanner.scan(
                "SELECT * FROM /* outer /* nested */ */ analytics.events", SCHEMAS),
                contains(new Reference("analytics", "events")));
    }

    @Test
    void ignoresReferencesInsideDollarQuotesWithCustomTag() {
        assertThat(ExternalReferenceScanner.scan("SELECT $sql$ FROM analytics.events $sql$", SCHEMAS), empty());
        assertThat(ExternalReferenceScanner.scan(
                "SELECT $sql$ FROM analytics.events $sql$ FROM analytics.events", SCHEMAS),
                contains(new Reference("analytics", "events")));
    }

    @Test
    void findsObjectsCreatedInAnExternalSchemaWhateverTheirKind() {
        for (String sql : List.of("CREATE SEQUENCE analytics.ids",
                "CREATE OR REPLACE FUNCTION analytics.f(int) RETURNS int AS $$ SELECT 1 $$ LANGUAGE sql",
                "CREATE EXTERNAL FUNCTION analytics.f(int) RETURNS int VOLATILE LAMBDA 'f' IAM_ROLE 'r'",
                "CREATE MATERIALIZED VIEW analytics.mv AS SELECT 1",
                "create table if not exists analytics.t (id int)")) {
            assertThat(sql, ExternalReferenceScanner.schemaChangeTarget(sql, SCHEMAS).map(Reference::schema),
                    equalTo(Optional.of("analytics")));
        }
    }

    @Test
    void findsAnyAlterationOfAnExternalSchema() {
        for (String sql : List.of("ALTER SCHEMA analytics OWNER TO bob", "ALTER SCHEMA analytics RENAME TO other",
                "alter schema if exists analytics owner to bob")) {
            assertThat(sql, ExternalReferenceScanner.schemaChangeTarget(sql, SCHEMAS),
                    equalTo(Optional.of(new Reference("analytics", ""))));
        }
    }

    @Test
    void leavesLocalObjectsAndReadsOfExternalTablesAlone() {
        for (String sql : List.of("CREATE SEQUENCE public.ids", "CREATE TABLE t (id int REFERENCES analytics.x)",
                "CREATE TABLE t AS SELECT * FROM analytics.events", "CREATE VIEW v AS SELECT * FROM analytics.events",
                "CREATE INDEX i ON public.t (id)", "ALTER SCHEMA public OWNER TO bob", "SELECT * FROM analytics.events",
                "CREATE EXTERNAL SCHEMA analytics FROM POSTGRES DATABASE 'db' URI 'h' IAM_ROLE 'r' SECRET_ARN 's'")) {
            assertThat(sql, ExternalReferenceScanner.schemaChangeTarget(sql, SCHEMAS), equalTo(Optional.empty()));
        }
    }

    @Test
    void listsTheUnqualifiedRelationsAStatementNames() {
        assertThat(ExternalReferenceScanner.unqualifiedTables(
                "SELECT * FROM orders o, customers JOIN lines AS l ON l.id = o.id WHERE o.id IN (SELECT id FROM refunds)"),
                contains("orders", "customers", "lines", "refunds"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("INSERT INTO audit SELECT * FROM public.t"),
                contains("audit"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("UPDATE orders SET id = 1"), contains("orders"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("DELETE FROM orders USING lines WHERE true"),
                contains("orders", "lines"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("TRUNCATE orders, public.audit, ONLY lines"),
                contains("orders", "lines"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("DROP TABLE IF EXISTS orders, public.audit"),
                contains("orders"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("ALTER TABLE ONLY orders ADD COLUMN c int"),
                contains("orders"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("COPY orders FROM STDIN"),
                contains("orders"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("COPY (SELECT * FROM orders) TO STDOUT"),
                contains("orders"));
        assertThat(ExternalReferenceScanner.unqualifiedTables(
                "COPY (SELECT EXTRACT(YEAR FROM created_at) FROM orders) TO STDOUT"),
                contains("orders"));
    }

    @Test
    void detectsTransactionControlInStatements() {
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "SELECT * FROM apg.orders;"), equalTo(true));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "SELECT * FROM apg.orders"), equalTo(true));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "SET timezone = 'UTC'; SELECT * FROM apg.orders"), equalTo(true));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "SELECT CASE WHEN true THEN 1 END FROM apg.orders"), equalTo(true));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "BEGIN; SELECT * FROM apg.orders; COMMIT;"), equalTo(false));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "START TRANSACTION"), equalTo(false));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "END;"), equalTo(false));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "ABORT; SELECT * FROM apg.orders"), equalTo(false));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "SELECT 1; abort"), equalTo(false));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl(
                "SELECT abort FROM apg.orders"), equalTo(true));
        assertThat(ExternalReferenceScanner.hasNoTransactionControl("  "), equalTo(false));
    }

    @Test
    void detectsCopyFromStdinStatements() {
        assertThat(ExternalReferenceScanner.hasCopyFromStdin(
                "COPY public.local_orders FROM STDIN; SELECT * FROM apg.orders"), equalTo(true));
        assertThat(ExternalReferenceScanner.hasCopyFromStdin(
                "SELECT * FROM apg.orders; COPY local_orders (id, name) FROM stdin WITH (FORMAT csv)"),
                equalTo(true));
        assertThat(ExternalReferenceScanner.hasCopyFromStdin(
                "COPY (SELECT * FROM apg.orders) TO STDOUT"), equalTo(false));
        assertThat(ExternalReferenceScanner.hasCopyFromStdin(
                "SELECT * FROM apg.orders"), equalTo(false));
    }

    @Test
    void detectsCreateViewStatements() {
        for (String sql : List.of("CREATE VIEW v AS SELECT 1", "CREATE OR REPLACE VIEW public.v AS SELECT 1",
                "CREATE MATERIALIZED VIEW mv AS SELECT 1", "CREATE TEMP VIEW tv AS SELECT 1")) {
            assertThat(sql, ExternalReferenceScanner.createsView(sql), equalTo(true));
        }
        for (String sql : List.of("CREATE TABLE t (id int)", "SELECT * FROM v", "DROP VIEW v")) {
            assertThat(sql, ExternalReferenceScanner.createsView(sql), equalTo(false));
        }
    }

    @Test
    void leavesAliasesCtesFunctionsAndExpressionFromsOutOfTheUnqualifiedRelations() {
        for (String sql : List.of("SELECT * FROM public.orders o JOIN public.lines l USING (id)",
                "WITH recent AS (SELECT 1), \"Other\" (a) AS (SELECT 2) SELECT * FROM recent, \"Other\"",
                "SELECT * FROM generate_series(1, 3)", "SELECT EXTRACT(year FROM ts) FROM public.t",
                "SELECT a IS DISTINCT FROM b FROM public.t", "SELECT * INTO copy FROM public.t",
                "SELECT 'FROM orders'")) {
            assertThat(sql, ExternalReferenceScanner.unqualifiedTables(sql), empty());
        }
    }

    @Test
    void tellsWhenAStatementCreatesAnObjectUnderAnUnqualifiedName() {
        for (String sql : List.of("CREATE TABLE t (id int)", "create table if not exists t (id int)",
                "CREATE OR REPLACE VIEW v AS SELECT 1", "CREATE MATERIALIZED VIEW mv AS SELECT 1",
                "CREATE EXTERNAL FUNCTION f(int) RETURNS int VOLATILE LAMBDA 'f' IAM_ROLE 'r'",
                "CREATE SEQUENCE s", "SELECT * INTO copy FROM public.t")) {
            assertThat(sql, ExternalReferenceScanner.createsUnqualifiedObject(sql), equalTo(true));
        }
        for (String sql : List.of("CREATE TABLE public.t (id int)", "CREATE TEMP TABLE t (id int)",
                "SELECT * INTO TEMP copy FROM public.t", "INSERT INTO t VALUES (1)", "CREATE SCHEMA s",
                "CREATE DATABASE d", "CREATE INDEX i ON t (id)", "CREATE TABLE \"T\".x (id int)")) {
            assertThat(sql, ExternalReferenceScanner.createsUnqualifiedObject(sql), equalTo(false));
        }
    }

    @Test
    void findsRelationsReadThroughTheTableQueryForm() {
        for (String sql : List.of("TABLE analytics.events", "table analytics.events ORDER BY 1 LIMIT 5",
                "SELECT 1; TABLE analytics.events", "SELECT * FROM (TABLE analytics.events) e",
                "WITH e AS (TABLE analytics.events) SELECT * FROM e",
                "SELECT * FROM public.t UNION ALL TABLE analytics.events",
                "SELECT * FROM public.t EXCEPT TABLE analytics.events",
                "CREATE TABLE public.copy AS TABLE analytics.events",
                "INSERT INTO public.copy TABLE analytics.events",
                "INSERT INTO public.copy (id) TABLE analytics.events")) {
            assertThat(sql, ExternalReferenceScanner.scan(sql, SCHEMAS),
                    contains(new Reference("analytics", "events")));
        }
        assertThat(ExternalReferenceScanner.unqualifiedTables("TABLE events"), contains("events"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("SELECT 1 UNION TABLE events"), contains("events"));
        assertThat(ExternalReferenceScanner.unqualifiedTables("INSERT INTO public.t TABLE events"),
                contains("events"));
    }

    @Test
    void ddlThatNamesATableIsNotATableQuery() {
        for (String sql : List.of("CREATE TABLE analytics.events (id int)", "DROP TABLE analytics.events",
                "ALTER TABLE analytics.events ADD COLUMN x int", "TRUNCATE TABLE analytics.events",
                "LOCK TABLE analytics.events", "GRANT SELECT ON TABLE analytics.events TO bob",
                "COMMENT ON TABLE analytics.events IS 'x'", "CREATE TEMP TABLE analytics.events (id int)")) {
            assertThat(sql, ExternalReferenceScanner.scan(sql, SCHEMAS), empty());
        }
    }
}

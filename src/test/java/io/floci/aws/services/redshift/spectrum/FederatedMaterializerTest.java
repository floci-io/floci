package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.ResolvedBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FederatedMaterializerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = ACCOUNT + ":c";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final FederatedSchemaBinding BINDING = new FederatedSchemaBinding(ACCOUNT, CLUSTER, "dev", "apg",
            FederatedEngine.POSTGRES, "orders", "sales", "localhost", 15432,
            ROLE, "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");
    private static final FederatedSchemaBinding MYSQL_BINDING = new FederatedSchemaBinding(ACCOUNT, CLUSTER, "dev",
            "ams", FederatedEngine.MYSQL, "shop", null, "localhost", 13306,
            ROLE, "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");

    private FederatedTargetResolver targetResolver;
    private RecordingBackend backend;
    private FederatedMaterializer materializer;
    private Connection connection;
    private Statement txStatement;
    private PreparedStatement catalogStatement;
    private Statement queryStatement;

    private static class RecordingBackend implements BackendSql {
        private final List<String> statements = new ArrayList<>();
        private final List<String> copySqls = new ArrayList<>();
        private final List<String> copyPayloads = new ArrayList<>();
        private boolean permitsCachePublication = true;
        private Object connectionKey;

        @Override
        public Object connectionKey() {
            return connectionKey;
        }

        @Override
        public boolean permitsCachePublication() {
            return permitsCachePublication;
        }

        @Override
        public void execute(String sql) {
            statements.add(sql);
        }

        @Override
        public long copyIn(String sql, InputStream csv) {
            copySqls.add(sql);
            try {
                String payload = new String(csv.readAllBytes(), StandardCharsets.UTF_8);
                copyPayloads.add(payload);
                return payload.isEmpty() ? 0 : payload.split("\n", -1).length - 1;
            } catch (IOException exception) {
                throw new SpectrumReadException("58030", "copyIn failed", exception);
            }
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        targetResolver = mock(FederatedTargetResolver.class);
        backend = new RecordingBackend();
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)),
                JacksonConfig.jsonMapper());
        materializer = new FederatedMaterializer(targetResolver, metadata);

        connection = mock(Connection.class);
        txStatement = mock(Statement.class);
        catalogStatement = mock(PreparedStatement.class);
        queryStatement = mock(Statement.class);
        when(targetResolver.resolve(any(), any(), any())).thenReturn(
                new ResolvedBackend("runtime-1", DatabaseEngine.POSTGRES, "orders", "u", "p"));
        when(targetResolver.openConnection(any())).thenReturn(new BackendConnection(connection, RdsBackendGate.Lease.NONE));
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        when(connection.prepareStatement(anyString())).thenReturn(catalogStatement);
    }

    private void stubSingleTableCatalog(String tableName, String typeName, String formattedType) throws Exception {
        ResultSet catalogRows = mock(ResultSet.class);
        when(catalogRows.next()).thenReturn(true, false);
        when(catalogRows.getString(1)).thenReturn(tableName);
        when(catalogRows.getString(2)).thenReturn("r");
        when(catalogRows.getString(3)).thenReturn("id");
        when(catalogRows.getString(4)).thenReturn(typeName);
        when(catalogRows.getString(5)).thenReturn("b");
        when(catalogRows.getString(6)).thenReturn("N");
        when(catalogRows.getString(7)).thenReturn(formattedType);
        when(catalogRows.getBoolean(8)).thenReturn(false);
        when(catalogStatement.executeQuery()).thenReturn(catalogRows);
    }

    private void stubDataRows(Object... values) throws Exception {
        ResultSet dataRows = mock(ResultSet.class);
        Boolean[] hasMore = new Boolean[values.length];
        for (int i = 0; i < values.length; i++) {
            hasMore[i] = i < values.length - 1;
        }
        when(dataRows.next()).thenReturn(values.length > 0, hasMore);
        if (values.length > 0) {
            Object[] rest = new Object[values.length - 1];
            System.arraycopy(values, 1, rest, 0, rest.length);
            when(dataRows.getObject(1)).thenReturn(values[0], rest);
        }
        when(queryStatement.executeQuery(anyString())).thenReturn(dataRows);
    }

    private static SpectrumSession session(String database, boolean inTransaction) {
        return new SpectrumSession(ACCOUNT, CLUSTER, database, List.of(ROLE), inTransaction);
    }

    @Test
    void rejectsUnassociatedIamRoleWith42501() {
        SpectrumSession unassociated = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), false);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> materializer.materialize(backend, unassociated, BINDING, Set.of("items"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("42501"));
        assertThat(error.getMessage(), containsString("not associated"));
        verifyNoInteractions(targetResolver);
    }

    @Test
    void materializesViaCopyInWithFetchSizeTimeoutAndRefillsInPlaceOnNextQuery() throws Exception {
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(42);
        SpectrumSession session = session("dev", false);

        materializer.materialize(backend, session, BINDING, Set.of("items"), "us-east-1");

        verify(connection).setAutoCommit(false);
        verify(txStatement).setQueryTimeout(30);
        verify(txStatement).execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
        verify(catalogStatement).setQueryTimeout(30);
        verify(queryStatement).setQueryTimeout(30);
        verify(queryStatement).setFetchSize(500);
        verify(connection).rollback();

        assertThat(backend.statements.get(0), containsString("CREATE TEMP TABLE \"floci_fed_stg_"));
        assertThat(backend.copySqls.get(0), containsString("COPY pg_temp.\"floci_fed_stg_"));
        assertThat(backend.copySqls.get(0), containsString("FORMAT csv, NULL '\\N'"));
        assertThat(backend.copyPayloads.get(0), equalTo("42\n"));
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS \"apg\".\"items\"; CREATE TABLE \"apg\".\"items\" (\"id\" INTEGER); INSERT INTO \"apg\".\"items\" SELECT * FROM pg_temp.\"floci_fed_stg_"));

        String svvSql = backend.statements.get(2);
        assertThat(svvSql, containsString("refresh_external_catalog(E'apg'"));
        int start = svvSql.indexOf("E'{");
        int end = svvSql.lastIndexOf("}'::jsonb");
        String jsonText = svvSql.substring(start + 2, end + 1).replace("\\\\", "\\").replace("''", "'");
        JsonNode payload = JacksonConfig.jsonMapper().readTree(jsonText);
        assertThat(payload.path("tables").get(0).path("tablename").asString(), equalTo("items"));
        assertThat(payload.path("columns").get(0).path("external_type").asString(), equalTo("INTEGER"));

        // Second query with identical column definitions refills via CREATE TABLE IF NOT EXISTS + TRUNCATE
        backend.statements.clear();
        backend.copyPayloads.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(99);

        materializer.materialize(backend, session, BINDING, Set.of("items"), "us-east-1");

        assertThat(backend.copyPayloads.get(0), equalTo("99\n"));
        assertThat(backend.statements.get(1), containsString("CREATE TABLE IF NOT EXISTS \"apg\".\"items\" (\"id\" INTEGER); TRUNCATE \"apg\".\"items\"; INSERT INTO \"apg\".\"items\" SELECT * FROM pg_temp.\"floci_fed_stg_"));
        assertThat(backend.statements.get(1), not(containsString("DROP TABLE IF EXISTS")));
    }

    @Test
    void streamsCsvSafelyAndMapsByteaAsText() throws Exception {
        ResultSet catalogRows = mock(ResultSet.class);
        when(catalogRows.next()).thenReturn(true, true, true, true, true, false);
        when(catalogRows.getString(1)).thenReturn("edge", "edge", "edge", "edge", "edge");
        when(catalogRows.getString(2)).thenReturn("r", "r", "r", "r", "r");
        when(catalogRows.getString(3)).thenReturn("f4", "f8", "raw", "txt", "ts");
        when(catalogRows.getString(4)).thenReturn("float4", "float8", "bytea", "text", "timestamptz");
        when(catalogRows.getString(5)).thenReturn("b", "b", "b", "b", "b");
        when(catalogRows.getString(6)).thenReturn("N", "N", "N", "S", "D");
        when(catalogRows.getString(7)).thenReturn("real", "double precision", "bytea", "text",
                "timestamp with time zone");
        when(catalogRows.getBoolean(8)).thenReturn(true, true, true, true, true);
        when(catalogStatement.executeQuery()).thenReturn(catalogRows);

        ResultSet dataRows = mock(ResultSet.class);
        when(dataRows.next()).thenReturn(true, false);
        when(dataRows.getObject(1)).thenReturn(Float.NaN);
        when(dataRows.getObject(2)).thenReturn(Double.NEGATIVE_INFINITY);
        when(dataRows.getObject(3)).thenReturn("\\x0aff");
        when(dataRows.getObject(4)).thenReturn("a,b\"c\nd");
        when(dataRows.getObject(5)).thenReturn(null);
        when(queryStatement.executeQuery(anyString())).thenReturn(dataRows);

        materializer.materialize(backend, session("dev", false), BINDING, Set.of("edge"), "us-east-1");

        assertThat(backend.statements.get(0), containsString("\"raw\" VARCHAR(65535)"));
        assertThat(backend.copyPayloads.get(0), equalTo("NaN,-Infinity,\\x0aff,\"a,b\"\"c\nd\",\\N\n"));
    }

    @Test
    void quotesEndOfDataMarkerSoLaterRowsAreKept() throws Exception {
        stubSingleTableCatalog("notes", "text", "text");
        ResultSet dataRows = mock(ResultSet.class);
        when(dataRows.next()).thenReturn(true, true, true, false);
        when(dataRows.getObject(1)).thenReturn("before", "\\.", "after");
        when(queryStatement.executeQuery(anyString())).thenReturn(dataRows);

        materializer.materialize(backend, session("dev", false), BINDING, Set.of("notes"), "us-east-1");

        assertThat(backend.copyPayloads.get(0), equalTo("before\n\"\\.\"\nafter\n"));
    }

    @Test
    void enforcesRowLimitAndCleansUpTempStagingTableOnFailure() throws Exception {
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)),
                JacksonConfig.jsonMapper());
        FederatedMaterializer limited = new FederatedMaterializer(targetResolver, metadata, 1L);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1, 2);

        SpectrumReadException error = assertThrows(SpectrumReadException.class,
                () -> limited.materialize(backend, session("dev", false), BINDING, Set.of("items"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("58030"));
        assertThat(error.getMessage(), containsString("row limit"));
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS pg_temp.\"floci_fed_stg_"));
    }

    @Test
    void stagesMultipleTablesAndSwapsThemAtomicallyInOneStatement() throws Exception {
        ResultSet catalogRows = mock(ResultSet.class);
        when(catalogRows.next()).thenReturn(true, true, false);
        when(catalogRows.getString(1)).thenReturn("a_orders", "b_items");
        when(catalogRows.getString(2)).thenReturn("r", "r");
        when(catalogRows.getString(3)).thenReturn("id", "id");
        when(catalogRows.getString(4)).thenReturn("int4", "int4");
        when(catalogRows.getString(5)).thenReturn("b", "b");
        when(catalogRows.getString(6)).thenReturn("N", "N");
        when(catalogRows.getString(7)).thenReturn("integer", "integer");
        when(catalogRows.getBoolean(8)).thenReturn(false, false);
        when(catalogStatement.executeQuery()).thenReturn(catalogRows);

        Statement secondQuery = mock(Statement.class);
        when(connection.createStatement()).thenReturn(txStatement, queryStatement, secondQuery);
        ResultSet rows1 = mock(ResultSet.class);
        when(rows1.next()).thenReturn(true, false);
        when(rows1.getObject(1)).thenReturn(10);
        when(queryStatement.executeQuery(anyString())).thenReturn(rows1);
        ResultSet rows2 = mock(ResultSet.class);
        when(rows2.next()).thenReturn(true, false);
        when(rows2.getObject(1)).thenReturn(20);
        when(secondQuery.executeQuery(anyString())).thenReturn(rows2);

        materializer.materialize(backend, session("dev", false), BINDING, Set.of("b_items", "a_orders"), "us-east-1");

        assertThat(backend.copyPayloads, hasSize(2));
        String swapSql = backend.statements.get(2);
        assertThat(swapSql, containsString("CREATE TABLE \"apg\".\"a_orders\""));
        assertThat(swapSql, containsString("CREATE TABLE \"apg\".\"b_items\""));
        assertThat(swapSql, not(endsWith(";")));
        assertThat(PostgresExtendedBackendSession.atomicCommand(swapSql), not(containsString("; ;")));
    }

    @Test
    void swapSqlSeparatesStatementsWithoutATrailingSemicolonSoTheDoBlockParses() {
        List<FederatedMaterializer.StagedTable> staged = List.of(
                new FederatedMaterializer.StagedTable("k1", "\"id\" INTEGER", "pg_temp.\"s1\"",
                        "\"apg\".\"a\"", false),
                new FederatedMaterializer.StagedTable("k2", "\"id\" INTEGER", "pg_temp.\"s2\"",
                        "\"apg\".\"b\"", true));

        String swapSql = FederatedMaterializer.swapSql(staged);

        assertThat(swapSql, equalTo("DROP TABLE IF EXISTS \"apg\".\"a\"; "
                + "CREATE TABLE \"apg\".\"a\" (\"id\" INTEGER); "
                + "INSERT INTO \"apg\".\"a\" SELECT * FROM pg_temp.\"s1\"; "
                + "DROP TABLE pg_temp.\"s1\"; "
                + "CREATE TABLE IF NOT EXISTS \"apg\".\"b\" (\"id\" INTEGER); "
                + "TRUNCATE \"apg\".\"b\"; "
                + "INSERT INTO \"apg\".\"b\" SELECT * FROM pg_temp.\"s2\"; "
                + "DROP TABLE pg_temp.\"s2\""));
        String wrapped = PostgresExtendedBackendSession.atomicCommand(swapSql);
        assertThat(wrapped, containsString("DROP TABLE pg_temp.\"s2\"; END $floci_"));
        assertThat(wrapped, not(containsString("; ;")));
    }

    @Test
    void extendedProtocolStagesSignaturesAndPublishesOnCommit() throws Exception {
        backend.permitsCachePublication = false;
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1);

        materializer.materialize(backend, session("dev", false), BINDING, Set.of("items"), "us-east-1");
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS \"apg\".\"items\""));

        // Re-reading in same backend cycle (e.g. Execute after Bind) sees pending signature and refills in place
        backend.statements.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(2);
        materializer.materialize(backend, session("dev", false), BINDING, Set.of("items"), "us-east-1");
        assertThat(backend.statements.get(1), containsString("TRUNCATE \"apg\".\"items\""));

        // Commit publishes signature so a new backend also refills in place
        materializer.finishCycle(backend, true);
        RecordingBackend nextBackend = new RecordingBackend();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(3);
        materializer.materialize(nextBackend, session("dev", false), BINDING, Set.of("items"), "us-east-1");
        assertThat(nextBackend.statements.get(1), containsString("TRUNCATE \"apg\".\"items\""));
    }

    @Test
    void reusesSnapshotWithinTransactionUntilFinishCycle() throws Exception {
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1);
        SpectrumSession txSession = session("dev", true);

        materializer.materialize(backend, txSession, BINDING, Set.of("items"), "us-east-1");
        materializer.materialize(backend, txSession, BINDING, Set.of("items"), "us-east-1");
        verify(targetResolver, times(1)).openConnection(any());

        materializer.finishCycle(backend, true);
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(2);
        materializer.materialize(backend, txSession, BINDING, Set.of("items"), "us-east-1");
        verify(targetResolver, times(2)).openConnection(any());
    }

    @Test
    void throws42P01WhenRequestedTableDoesNotExistInSourceSchema() throws Exception {
        stubSingleTableCatalog("other_table", "int4", "integer");

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> materializer.materialize(backend, session("dev", false), BINDING,
                        Set.of("missing_table"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("42P01"));
        assertThat(error.getMessage(), containsString("apg.missing_table"));
    }

    @Test
    void renameDatabasePreservesSavedDefinitionsAndForgetSchemaClearsThem() throws Exception {
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1);
        materializer.materialize(backend, session("dev", false), BINDING, Set.of("items"), "us-east-1");

        materializer.renameDatabase(CLUSTER, "dev", "dw");
        backend.statements.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(2);
        materializer.materialize(backend, session("dw", false), BINDING.withDatabaseName("dw"),
                Set.of("items"), "us-east-1");
        assertThat(backend.statements.get(1), containsString("TRUNCATE \"apg\".\"items\""));

        materializer.forgetSchema(CLUSTER, "dw", "apg");
        backend.statements.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(3);
        materializer.materialize(backend, session("dw", false), BINDING.withDatabaseName("dw"),
                Set.of("items"), "us-east-1");
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS \"apg\".\"items\""));
    }

    @Test
    void releasesFirstTableLockWhenAcquiringSecondTableLockIsInterrupted() throws Exception {
        CountDownLatch holderEnteredCopy = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        RecordingBackend holderBackend = new RecordingBackend() {
            @Override
            public long copyIn(String sql, InputStream csv) {
                holderEnteredCopy.countDown();
                try {
                    if (!releaseHolder.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("holder latch timed out");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                return super.copyIn(sql, csv);
            }
        };
        stubSingleTableCatalog("orders", "int4", "integer");
        stubDataRows(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = executor.submit(() -> materializer.materialize(
                    holderBackend, session("dev", false), BINDING, Set.of("orders"), "us-east-1"));
            assertThat(holderEnteredCopy.await(5, TimeUnit.SECONDS), equalTo(true));

            // Prepare a second connection whose catalog has both alpha (not locked) and orders (locked by holder).
            Connection secondConnection = mock(Connection.class);
            Statement secondTx = mock(Statement.class);
            Statement secondQuery = mock(Statement.class);
            PreparedStatement secondCatalog = mock(PreparedStatement.class);
            ResultSet secondCatalogRs = mock(ResultSet.class);
            when(secondCatalogRs.next()).thenReturn(true, true, false);
            when(secondCatalogRs.getString(1)).thenReturn("alpha", "orders");
            when(secondCatalogRs.getString(2)).thenReturn("r", "r");
            when(secondCatalogRs.getString(3)).thenReturn("id", "id");
            when(secondCatalogRs.getString(4)).thenReturn("int4", "int4");
            when(secondCatalogRs.getString(5)).thenReturn("b", "b");
            when(secondCatalogRs.getString(6)).thenReturn("N", "N");
            when(secondCatalogRs.getString(7)).thenReturn("integer", "integer");
            when(secondCatalogRs.getBoolean(8)).thenReturn(false, false);
            when(secondCatalog.executeQuery()).thenReturn(secondCatalogRs);
            when(secondConnection.prepareStatement(anyString())).thenReturn(secondCatalog);
            when(secondConnection.createStatement()).thenReturn(secondTx, secondQuery);
            when(targetResolver.openConnection(any())).thenReturn(
                    new BackendConnection(secondConnection, () -> { }),
                    new BackendConnection(connection, () -> { }));

            CountDownLatch waiterStarted = new CountDownLatch(1);
            Future<SpectrumReadException> waiter = executor.submit(() -> {
                waiterStarted.countDown();
                return assertThrows(SpectrumReadException.class, () -> materializer.materialize(
                        new RecordingBackend(), session("dev", false), BINDING, Set.of("alpha", "orders"),
                        "us-east-1"));
            });
            assertThat(waiterStarted.await(5, TimeUnit.SECONDS), equalTo(true));
            // Interrupt the waiter while it is blocked on "orders" after having acquired "alpha".
            Thread.sleep(150);
            waiter.cancel(true);
            releaseHolder.countDown();
            holder.get(5, TimeUnit.SECONDS);

            // "alpha" must have been unlocked so a subsequent materialize of "alpha" succeeds without waiting.
            when(connection.createStatement()).thenReturn(txStatement, queryStatement);
            stubSingleTableCatalog("alpha", "int4", "integer");
            stubDataRows(2);
            materializer.materialize(backend, session("dev", false), BINDING, Set.of("alpha"), "us-east-1");
            assertThat(backend.statements.get(1), containsString("CREATE TABLE \"apg\".\"alpha\""));
        } finally {
            releaseHolder.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void publishesPendingSignaturesStagedByAnotherBackendOnSameConnectionKey() throws Exception {
        Object socketKey = new Object();
        RecordingBackend stagingBackend = new RecordingBackend();
        stagingBackend.connectionKey = socketKey;
        stagingBackend.permitsCachePublication = false;

        RecordingBackend cycleBackend = new RecordingBackend();
        cycleBackend.connectionKey = socketKey;

        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1);
        materializer.materialize(stagingBackend, session("dev", false), BINDING, Set.of("items"), "us-east-1");
        assertThat(stagingBackend.statements.get(1), containsString("DROP TABLE IF EXISTS \"apg\".\"items\""));

        materializer.finishCycle(cycleBackend, true);

        backend.statements.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(2);
        materializer.materialize(backend, session("dev", false), BINDING, Set.of("items"), "us-east-1");
        assertThat(backend.statements.get(1), containsString("TRUNCATE \"apg\".\"items\""));
    }

    @Test
    void materializesMysqlTableInReadCommittedReadOnlyTransactionWithStreamingFetch() throws Exception {
        FederatedSchemaBinding mysql = new FederatedSchemaBinding(ACCOUNT, CLUSTER, "dev", "ams",
                FederatedEngine.MYSQL, "shop", null, "localhost", 13306,
                ROLE, "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");
        when(targetResolver.resolve(any(), any(), any())).thenReturn(
                new ResolvedBackend("runtime-2", DatabaseEngine.MYSQL, "shop", "u", "p"));
        ResultSet catalogRows = mock(ResultSet.class);
        when(catalogRows.next()).thenReturn(true, true, true, true, false);
        when(catalogRows.getString(1)).thenReturn("customers", "customers", "customers", "customers");
        when(catalogRows.getString(2)).thenReturn("BASE TABLE", "BASE TABLE", "BASE TABLE", "BASE TABLE");
        when(catalogRows.getString(3)).thenReturn("id", "active", "born", "note");
        when(catalogRows.getString(4)).thenReturn("int", "tinyint", "date", "enum");
        when(catalogRows.getString(5)).thenReturn("int unsigned", "tinyint(1)", "date", "enum('a','b')");
        when(catalogRows.getString(6)).thenReturn("NO", "YES", "YES", "YES");
        when(catalogRows.getObject(7)).thenReturn(null, null, null, 1L);
        when(catalogRows.getObject(8)).thenReturn(10L, 3L, null, null);
        when(catalogRows.getObject(9)).thenReturn(0L, 0L, null, null);
        when(catalogStatement.executeQuery()).thenReturn(catalogRows);
        ResultSet dataRows = mock(ResultSet.class);
        when(dataRows.next()).thenReturn(true, false);
        when(dataRows.getObject(1)).thenReturn(4294967295L);
        when(dataRows.getObject(2)).thenReturn(1L);
        when(dataRows.getObject(3)).thenReturn(null);
        when(dataRows.getObject(4)).thenReturn("a");
        when(queryStatement.executeQuery(anyString())).thenReturn(dataRows);

        materializer.materialize(backend, session("dev", false), mysql, Set.of("customers"), "us-east-1");

        verify(txStatement).execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY");
        verify(connection).prepareStatement(contains("information_schema.COLUMNS"));
        verify(catalogStatement).setString(1, "shop");
        verify(queryStatement).setFetchSize(Integer.MIN_VALUE);
        verify(queryStatement).executeQuery("SELECT `id`, (`active` <> 0), CASE WHEN CAST(`born` AS CHAR) "
                + "LIKE '0000-00-00%' THEN NULL ELSE CAST(`born` AS CHAR) END, CAST(`note` AS CHAR) "
                + "FROM `shop`.`customers`");
        verify(connection).rollback();
        assertThat(backend.statements.get(0), containsString(
                "(\"id\" BIGINT, \"active\" BOOLEAN, \"born\" DATE, \"note\" VARCHAR(65535))"));
        assertThat(backend.copyPayloads.get(0), equalTo("4294967295,1,\\N,a\n"));
        assertThat(backend.statements.get(1), containsString("CREATE TABLE \"ams\".\"customers\""));
        assertThat(backend.statements.get(2), containsString("refresh_external_catalog(E'ams'"));
    }

    @Test
    void refusesMysqlTimeOutsideRedshiftRange() throws Exception {
        FederatedSchemaBinding mysql = new FederatedSchemaBinding(ACCOUNT, CLUSTER, "dev", "ams",
                FederatedEngine.MYSQL, "shop", null, "localhost", 13306,
                ROLE, "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");
        ResultSet catalogRows = mock(ResultSet.class);
        when(catalogRows.next()).thenReturn(true, false);
        when(catalogRows.getString(1)).thenReturn("shifts");
        when(catalogRows.getString(2)).thenReturn("BASE TABLE");
        when(catalogRows.getString(3)).thenReturn("length");
        when(catalogRows.getString(4)).thenReturn("time");
        when(catalogRows.getString(5)).thenReturn("time");
        when(catalogRows.getString(6)).thenReturn("YES");
        when(catalogStatement.executeQuery()).thenReturn(catalogRows);
        stubDataRows("838:59:59");

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> materializer.materialize(backend, session("dev", false), mysql, Set.of("shifts"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("22008"));
        assertThat(error.getMessage(), containsString("838:59:59"));
        verify(connection).abort(any());
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS pg_temp.\"floci_fed_stg_"));
    }

    private void stubMysqlCatalog(String tableName, String columnName) throws Exception {
        ResultSet catalogRows = mock(ResultSet.class);
        when(catalogRows.next()).thenReturn(true, false);
        when(catalogRows.getString(1)).thenReturn(tableName);
        when(catalogRows.getString(2)).thenReturn("BASE TABLE");
        when(catalogRows.getString(3)).thenReturn(columnName);
        when(catalogRows.getString(4)).thenReturn("int");
        when(catalogRows.getString(5)).thenReturn("int");
        when(catalogRows.getString(6)).thenReturn("YES");
        when(catalogStatement.executeQuery()).thenReturn(catalogRows);
    }

    @Test
    void abortsTheMysqlConnectionWhenTheRowLimitIsExceededSoTheStreamIsNotDrained() throws Exception {
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)),
                JacksonConfig.jsonMapper());
        FederatedMaterializer limited = new FederatedMaterializer(targetResolver, metadata, 1L);
        stubMysqlCatalog("big", "id");
        stubDataRows(1, 2, 3);

        SpectrumReadException error = assertThrows(SpectrumReadException.class,
                () -> limited.materialize(backend, session("dev", false), MYSQL_BINDING, Set.of("big"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("58030"));
        verify(connection).abort(any());
    }

    @Test
    void stopsALoadThatOutlastsTheLoadTimeout() throws Exception {
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)),
                JacksonConfig.jsonMapper());
        FederatedMaterializer hurried = new FederatedMaterializer(targetResolver, metadata, 10L, Duration.ZERO);
        stubMysqlCatalog("slow", "id");
        stubDataRows(1);

        SpectrumReadException error = assertThrows(SpectrumReadException.class,
                () -> hurried.materialize(backend, session("dev", false), MYSQL_BINDING, Set.of("slow"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("57014"));
        assertThat(error.getMessage(), containsString("ams.slow"));
        verify(connection).abort(any());
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS pg_temp.\"floci_fed_stg_"));
    }

    @Test
    void doesNotAbortAPostgresConnectionOnFailure() throws Exception {
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)),
                JacksonConfig.jsonMapper());
        FederatedMaterializer limited = new FederatedMaterializer(targetResolver, metadata, 1L);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1, 2);

        assertThrows(SpectrumReadException.class,
                () -> limited.materialize(backend, session("dev", false), BINDING, Set.of("items"), "us-east-1"));

        verify(connection, never()).abort(any());
    }

    @Test
    void refusesSourceNamesPostgresWouldTruncateBeforeStagingAnything() throws Exception {
        String longTable = "t".repeat(64);
        stubMysqlCatalog(longTable, "id");
        SpectrumSqlException tableError = assertThrows(SpectrumSqlException.class,
                () -> materializer.materialize(backend, session("dev", false), MYSQL_BINDING, Set.of(longTable),
                        "us-east-1"));
        assertThat(tableError.sqlState(), equalTo("42622"));

        String longColumn = "é".repeat(32);
        stubMysqlCatalog("wide", longColumn);
        SpectrumSqlException columnError = assertThrows(SpectrumSqlException.class,
                () -> materializer.materialize(backend, session("dev", false), MYSQL_BINDING, Set.of("wide"),
                        "us-east-1"));
        assertThat(columnError.sqlState(), equalTo("42622"));
        assertThat(columnError.getMessage(), containsString("ams.wide"));

        assertThat(backend.statements, hasSize(0));
    }
}

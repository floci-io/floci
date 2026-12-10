package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.JdbcHandle;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.ResolvedBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FederatedPostgresMaterializerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = ACCOUNT + ":c";
    private static final FederatedSchemaBinding BINDING = new FederatedSchemaBinding(ACCOUNT, CLUSTER, "dev", "apg",
            FederatedEngine.POSTGRES, "orders", "sales", "localhost", 15432,
            "arn:aws:iam::000000000000:role/R", "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");

    private FederatedTargetResolver targetResolver;
    private RecordingBackend backend;
    private FederatedPostgresMaterializer materializer;
    private Connection connection;
    private Statement txStatement;
    private PreparedStatement catalogStatement;
    private Statement queryStatement;

    private static final class RecordingBackend implements BackendSql {
        private final List<String> statements = new ArrayList<>();

        @Override
        public boolean permitsCachePublication() {
            return true;
        }

        @Override
        public void execute(String sql) {
            statements.add(sql);
        }

        @Override
        public long copyIn(String sql, InputStream csv) {
            throw new UnsupportedOperationException("copyIn not used in FederatedPostgresMaterializerTest");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        targetResolver = mock(FederatedTargetResolver.class);
        backend = new RecordingBackend();
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(mock(GlueService.class),
                JacksonConfig.jsonMapper());
        materializer = new FederatedPostgresMaterializer(targetResolver, metadata);

        connection = mock(Connection.class);
        txStatement = mock(Statement.class);
        catalogStatement = mock(PreparedStatement.class);
        queryStatement = mock(Statement.class);
        when(targetResolver.resolve(any(), anyString(), any())).thenReturn(
                new ResolvedBackend("runtime-1", DatabaseEngine.POSTGRES, "orders", "u", "p"));
        when(targetResolver.openConnection(any())).thenReturn(new JdbcHandle(connection, RdsBackendGate.Lease.NONE));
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

    private void stubDataRows(Object value) throws Exception {
        ResultSet dataRows = mock(ResultSet.class);
        when(dataRows.next()).thenReturn(true, false);
        when(dataRows.getObject(1)).thenReturn(value);
        when(queryStatement.executeQuery(anyString())).thenReturn(dataRows);
    }

    @Test
    void materializesInRepeatableReadOnlyTransactionAndRefillsInPlaceOnNextQuery() throws Exception {
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(42);
        SpectrumSession session = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), false);

        materializer.materialize(backend, session, BINDING, Set.of("items"), "us-east-1");

        verify(connection).setAutoCommit(false);
        verify(txStatement).execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
        verify(connection).rollback();
        assertThat(backend.statements.get(0),
                equalTo("DROP TABLE IF EXISTS \"apg\".\"items\"; CREATE TABLE \"apg\".\"items\" (\"id\" INTEGER);"
                        + " INSERT INTO \"apg\".\"items\" VALUES (42);"));

        String svvSql = backend.statements.get(1);
        assertThat(svvSql, containsString("refresh_external_catalog(E'apg'"));
        int start = svvSql.indexOf("E'{");
        int end = svvSql.lastIndexOf("}'::jsonb");
        String jsonText = svvSql.substring(start + 2, end + 1).replace("\\\\", "\\").replace("''", "'");
        JsonNode payload = JacksonConfig.jsonMapper().readTree(jsonText);
        assertThat(payload.path("tables").get(0).path("tablename").asString(), equalTo("items"));
        assertThat(payload.path("columns").get(0).path("external_type").asString(), equalTo("INTEGER"));

        // Second query with identical column definitions refills via CREATE TABLE IF NOT EXISTS + TRUNCATE
        backend.statements.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(99);

        materializer.materialize(backend, session, BINDING, Set.of("items"), "us-east-1");

        assertThat(backend.statements.get(0),
                equalTo("CREATE TABLE IF NOT EXISTS \"apg\".\"items\" (\"id\" INTEGER); "
                        + "TRUNCATE \"apg\".\"items\"; INSERT INTO \"apg\".\"items\" VALUES (99);"));
        assertThat(backend.statements.get(0), not(containsString("DROP TABLE IF EXISTS")));
    }

    @Test
    void formatsNonFiniteFloatsByteaAndBackslashesSafely() throws Exception {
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
        when(dataRows.getObject(3)).thenReturn(new byte[]{0x0A, (byte) 0xFF});
        when(dataRows.getObject(4)).thenReturn("a'b\\c");
        when(dataRows.getObject(5)).thenReturn("2026-01-15 10:30:00+00");
        when(queryStatement.executeQuery(anyString())).thenReturn(dataRows);

        SpectrumSession session = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), false);
        materializer.materialize(backend, session, BINDING, Set.of("edge"), "us-east-1");

        String loadSql = backend.statements.get(0);
        assertThat(loadSql, containsString("E'NaN'"));
        assertThat(loadSql, containsString("E'-Infinity'"));
        assertThat(loadSql, containsString("decode('0aff', 'hex')::pg_catalog.varbyte"));
        assertThat(loadSql, containsString("E'a''b\\\\c'"));
        assertThat(loadSql, containsString("E'2026-01-15 10:30:00+00'"));
    }

    @Test
    void throws42P01WhenRequestedTableDoesNotExistInSourceSchema() throws Exception {
        stubSingleTableCatalog("other_table", "int4", "integer");
        SpectrumSession session = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), false);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> materializer.materialize(backend, session, BINDING, Set.of("missing_table"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("42P01"));
        assertThat(error.getMessage(), containsString("apg.missing_table"));
    }

    @Test
    void renameDatabasePreservesSavedDefinitionsAndForgetSchemaClearsThem() throws Exception {
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1);
        SpectrumSession devSession = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), false);
        materializer.materialize(backend, devSession, BINDING, Set.of("items"), "us-east-1");

        materializer.renameDatabase(CLUSTER, "dev", "dw");
        backend.statements.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(2);
        SpectrumSession dwSession = new SpectrumSession(ACCOUNT, CLUSTER, "dw", List.of(), false);
        materializer.materialize(backend, dwSession, BINDING.withDatabaseName("dw"), Set.of("items"), "us-east-1");
        assertThat(backend.statements.get(0),
                equalTo("CREATE TABLE IF NOT EXISTS \"apg\".\"items\" (\"id\" INTEGER); "
                        + "TRUNCATE \"apg\".\"items\"; INSERT INTO \"apg\".\"items\" VALUES (2);"));

        materializer.forgetSchema(CLUSTER, "dw", "apg");
        backend.statements.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(3);
        materializer.materialize(backend, dwSession, BINDING.withDatabaseName("dw"), Set.of("items"), "us-east-1");
        assertThat(backend.statements.get(0), containsString("DROP TABLE IF EXISTS \"apg\".\"items\";"));
    }
}

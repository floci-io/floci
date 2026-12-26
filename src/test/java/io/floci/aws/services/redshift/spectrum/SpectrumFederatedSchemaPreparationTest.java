package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class SpectrumFederatedSchemaPreparationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final String SECRET = "arn:aws:secretsmanager:us-east-1:000000000000:secret:pg-AbCdEf";
    private static final SpectrumSession SESSION = new SpectrumSession(ACCOUNT, ACCOUNT + ":c", "dev", List.of(), false);
    private static final String CREATE = "CREATE EXTERNAL SCHEMA apg FROM POSTGRES DATABASE 'orders' SCHEMA 'sales' "
            + "URI 'db.example.com' IAM_ROLE '" + ROLE + "' SECRET_ARN '" + SECRET + "'";
    private static final String CREATE_MYSQL = "CREATE EXTERNAL SCHEMA ams FROM MYSQL DATABASE 'shop' "
            + "URI 'mysql.example.com' PORT 3307 IAM_ROLE '" + ROLE + "' SECRET_ARN '" + SECRET + "'";

    private ExternalCatalogRegistry glueSchemas;
    private KinesisSchemaRegistry kinesisSchemas;
    private MskSchemaRegistry mskSchemas;
    private FederatedSchemaRegistry federatedSchemas;
    private ExternalTableMaterializer materializer;
    private FederatedMaterializer federatedMaterializer;
    private BackendSql backend;
    private SpectrumQueryPreparation preparation;

    @BeforeEach
    void setUp() {
        glueSchemas = mock(ExternalCatalogRegistry.class);
        kinesisSchemas = new KinesisSchemaRegistry(AccountAwareStorageBackend.<KinesisSchemaBinding>inMemory(ACCOUNT));
        mskSchemas = new MskSchemaRegistry(AccountAwareStorageBackend.<MskSchemaBinding>inMemory(ACCOUNT));
        federatedSchemas = new FederatedSchemaRegistry(
                AccountAwareStorageBackend.<FederatedSchemaBinding>inMemory(ACCOUNT));
        materializer = mock(ExternalTableMaterializer.class);
        federatedMaterializer = mock(FederatedMaterializer.class);
        backend = mock(BackendSql.class);
        when(backend.permitsCachePublication()).thenReturn(true);
        when(backend.queryString(argThat(sql -> sql != null
                        && sql.contains("FROM pg_catalog.pg_namespace WHERE nspname"))))
                .thenReturn(Optional.of("1"));
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(mock(GlueService.class), JacksonConfig.jsonMapper());
        KinesisStreamingViews views = new KinesisStreamingViews(
                new KinesisViewRegistry(AccountAwareStorageBackend.<KinesisViewBinding>inMemory(ACCOUNT)),
                null, null, null, Clock.systemUTC());
        preparation = new SpectrumQueryPreparation(glueSchemas, kinesisSchemas, mskSchemas, federatedSchemas,
                new ExternalFunctionRegistry(AccountAwareStorageBackend.<ExternalFunctionBinding>inMemory(ACCOUNT)),
                new LambdaUdfEvaluator(
                        new ExternalFunctionRegistry(AccountAwareStorageBackend.<ExternalFunctionBinding>inMemory(ACCOUNT)),
                        new ModelRegistry(AccountAwareStorageBackend.<ModelBinding>inMemory(ACCOUNT)),
                        new LambdaUdfInvoker(null, null, null, null, null, null), mock(RedshiftMlInvoker.class)),
                materializer, federatedMaterializer, new ExternalStatementParser(), mock(GlueService.class), metadata,
                new ExternalCatalogLocks(), views, MskStreamingViews.inMemory(),
                (accountId, clusterIdentifier) -> null, (statement, session, sql) -> { });
    }

    private Optional<FederatedSchemaBinding> bound(String schema) {
        return federatedSchemas.find(ACCOUNT, SESSION.clusterKey(), "dev", schema);
    }

    @Test
    void createsAPostgresSchemaListsItAsKindThreeAndRemembersTheBinding() {
        assertThat(preparation.handlesDdl(CREATE, SESSION), equalTo(true));
        assertThat(preparation.commandTag(CREATE), equalTo("CREATE EXTERNAL"));
        assertThat(preparation.prepare(CREATE, SESSION, backend), equalTo(true));

        verify(backend).execute("CREATE SCHEMA \"apg\"");
        verify(backend).execute(argThat(sql -> sql.contains("refresh_external_catalog(E'apg'")
                && sql.contains("\"eskind\":3") && sql.contains("\"databasename\":\"orders\"")));
        FederatedSchemaBinding binding = bound("apg").orElseThrow();
        assertThat(binding.engine(), equalTo(FederatedEngine.POSTGRES));
        assertThat(binding.federatedDatabase(), equalTo("orders"));
        assertThat(binding.federatedSchema(), equalTo("sales"));
        assertThat(binding.uri(), equalTo("db.example.com"));
        assertThat(binding.port(), equalTo(5432));
        assertThat(binding.iamRoleArn(), equalTo(ROLE));
        assertThat(binding.secretArn(), equalTo(SECRET));
    }

    @Test
    void createsAMysqlSchemaListedAsKindEight() {
        preparation.prepare(CREATE_MYSQL, SESSION, backend);

        verify(backend).execute(argThat(sql -> sql.contains("refresh_external_catalog(E'ams'")
                && sql.contains("\"eskind\":8") && sql.contains("\"databasename\":\"shop\"")));
        FederatedSchemaBinding binding = bound("ams").orElseThrow();
        assertThat(binding.engine(), equalTo(FederatedEngine.MYSQL));
        assertThat(binding.port(), equalTo(3307));
        assertThat(binding.federatedSchema(), equalTo(null));
    }

    @Test
    void doesNotBindUntilTheStatementCommits() {
        when(backend.permitsCachePublication()).thenReturn(false);

        preparation.prepare(CREATE, SESSION, backend);
        assertThat(bound("apg").isPresent(), equalTo(false));

        preparation.finishCycle(backend, true);
        assertThat(bound("apg").isPresent(), equalTo(true));
    }

    @Test
    void rejectsADuplicateSchemaUnlessItIsIfNotExists() {
        preparation.prepare(CREATE, SESSION, backend);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(CREATE, SESSION, backend));
        assertThat(error.sqlState(), equalTo("42P06"));

        assertThat(preparation.prepare(CREATE.replace("SCHEMA apg", "SCHEMA IF NOT EXISTS apg"), SESSION, backend),
                equalTo(true));
    }

    @Test
    void rejectsANameAnotherExternalSchemaUses() {
        mskSchemas.bind(new MskSchemaBinding(ACCOUNT, SESSION.clusterKey(), "dev", "apg", ROLE, "IAM",
                "arn:aws:kafka:us-east-1:000000000000:cluster/c/1"));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(CREATE, SESSION, backend));

        assertThat(error.sqlState(), equalTo("42P06"));
        verifyNoInteractions(backend);
    }

    @Test
    void otherExternalSchemasCannotTakeTheNameOfAFederatedSchema() {
        preparation.prepare(CREATE, SESSION, backend);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> preparation.prepare(
                "CREATE EXTERNAL SCHEMA apg FROM KINESIS IAM_ROLE '" + ROLE + "'", SESSION, backend));

        assertThat(error.sqlState(), equalTo("42P06"));
    }

    @Test
    void refusesToCreateTheSchemaInsideATransaction() {
        SpectrumSession transaction = new SpectrumSession(ACCOUNT, SESSION.clusterKey(), "dev", List.of(), true);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(CREATE, transaction, backend));

        assertThat(error.sqlState(), equalTo("0A000"));
        verifyNoInteractions(backend);
    }

    @Test
    void removesTheLocalSchemaWhenItsMetadataCannotBeWritten() {
        doThrow(new SpectrumReadException("XX000", "metadata write failed")).when(backend)
                .execute(argThat(sql -> sql.contains("refresh_external_catalog")));

        assertThrows(SpectrumReadException.class, () -> preparation.prepare(CREATE, SESSION, backend));

        verify(backend).execute("DROP SCHEMA \"apg\" CASCADE");
        assertThat(bound("apg").isPresent(), equalTo(false));
    }

    @Test
    void dropsTheSchemaItsMetadataAndItsBinding() {
        preparation.prepare(CREATE, SESSION, backend);
        String drop = "DROP SCHEMA IF EXISTS apg CASCADE";

        assertThat(preparation.handlesDdl(drop, SESSION), equalTo(true));
        assertThat(preparation.prepare(drop, SESSION, backend), equalTo(true));

        verify(backend).execute(argThat(sql -> sql.startsWith("DROP SCHEMA IF EXISTS \"apg\" CASCADE; ")
                && sql.contains("purge_external_schema(E'apg')")));
        assertThat(bound("apg").isPresent(), equalTo(false));
    }

    @Test
    void refusesToDropTheSchemaInsideATransaction() {
        preparation.prepare(CREATE, SESSION, backend);
        SpectrumSession transaction = new SpectrumSession(ACCOUNT, SESSION.clusterKey(), "dev", List.of(), true);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("DROP SCHEMA apg", transaction, backend));

        assertThat(error.sqlState(), equalTo("25001"));
        assertThat(bound("apg").isPresent(), equalTo(true));
    }

    @Test
    void refusesCreateExternalTableInAFederatedSchema() {
        preparation.prepare(CREATE, SESSION, backend);
        String createTable = "CREATE EXTERNAL TABLE apg.orders (id INT) STORED AS TEXTFILE LOCATION 's3://bucket/orders/'";

        assertThat(preparation.handlesDdl(createTable, SESSION), equalTo(true));
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(createTable, SESSION, backend));

        assertThat(error.sqlState(), equalTo("0A000"));
        assertThat(error.getMessage(), containsString("federated external schema"));
    }

    @Test
    void materializesMysqlFederatedTablesOnQualifiedRead() {
        preparation.prepare(CREATE_MYSQL, SESSION, backend);
        String read = "SELECT * FROM ams.customers c JOIN public.orders o ON o.customer_id = c.id";

        assertThat(preparation.referencesExternal(read, SESSION), equalTo(true));
        assertThat(preparation.prepare(read, SESSION, backend), equalTo(false));

        verify(federatedMaterializer).materialize(backend, SESSION, bound("ams").orElseThrow(),
                Set.of("customers"), null);
        verify(materializer, never()).ensureCurrent(any(), any(), any(), anyString(), anyString(), any());
    }

    @Test
    void readsThroughTheTableFormGoThroughTheFederatedReadAndCopyIsRefused() {
        preparation.prepare(CREATE_MYSQL, SESSION, backend);

        for (String read : List.of("TABLE ams.customers", "SELECT * FROM (TABLE ams.customers) c",
                "SELECT * FROM public.orders UNION ALL TABLE ams.customers")) {
            assertThat(read, preparation.referencesFederatedTable(read, SESSION), equalTo(true));
            preparation.prepare(read, SESSION, backend);
        }
        verify(federatedMaterializer, times(3)).materialize(backend, SESSION, bound("ams").orElseThrow(),
                Set.of("customers"), null);

        SpectrumSqlException copy = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("COPY ams.customers TO STDOUT", SESSION, backend));
        assertThat(copy.sqlState(), equalTo("0A000"));
    }

    @Test
    void materializesPostgresFederatedTablesOnQualifiedRead() {
        preparation.prepare(CREATE, SESSION, backend);
        String read = "SELECT * FROM apg.orders o JOIN apg.items i ON i.order_id = o.id";

        assertThat(preparation.referencesExternal(read, SESSION), equalTo(true));
        assertThat(preparation.prepare(read, SESSION, backend), equalTo(false));

        verify(federatedMaterializer).materialize(backend, SESSION, bound("apg").orElseThrow(),
                Set.of("orders", "items"), null);
    }

    @Test
    void searchPathSqlMatchesMaterializedTablesInFederatedSchemasAndDropForgetsSchema() {
        String searchSql = SpectrumQueryPreparation.federatedSearchPathSql(false, Set.of("orders"), Set.of("apg"));
        assertThat(searchSql, containsString("pg_catalog.pg_class"));
        assertThat(searchSql, containsString("pg_catalog.pg_namespace"));

        preparation.prepare(CREATE, SESSION, backend);
        assertThat(preparation.prepare("DROP SCHEMA apg", SESSION, backend), equalTo(true));
        verify(federatedMaterializer).forgetSchema(SESSION.clusterKey(), "dev", "apg");
    }

    @Test
    void refusesEveryWriteAndDdlThatTargetsTheSchema() {
        preparation.prepare(CREATE, SESSION, backend);

        for (String sql : List.of("INSERT INTO apg.orders VALUES (1)", "UPDATE apg.orders SET id = 2",
                "DELETE FROM apg.orders", "TRUNCATE apg.orders", "CREATE TABLE apg.t (id int)",
                "ALTER TABLE t SET SCHEMA apg", "ALTER SCHEMA apg RENAME TO other", "DROP TABLE apg.orders")) {
            assertThat(sql, preparation.referencesExternal(sql, SESSION), equalTo(true));
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                    () -> preparation.prepare(sql, SESSION, backend));
            assertThat(sql, error.sqlState(), equalTo("0A000"));
        }
        assertThat(bound("apg").isPresent(), equalTo(true));
    }

    @Test
    void refusesEveryObjectPutInTheSchemaWhateverStatementHandlesIt() {
        preparation.prepare(CREATE, SESSION, backend);
        clearInvocations(backend);

        for (String sql : List.of("CREATE SEQUENCE apg.ids",
                "CREATE FUNCTION apg.f(int) RETURNS int AS $$ SELECT 1 $$ LANGUAGE sql",
                "CREATE EXTERNAL FUNCTION apg.f(int) RETURNS int VOLATILE LAMBDA 'f' IAM_ROLE '" + ROLE + "'",
                "CREATE MATERIALIZED VIEW apg.mv AS SELECT * FROM public.orders",
                "ALTER SCHEMA apg OWNER TO bob")) {
            assertThat(sql, preparation.referencesExternal(sql, SESSION), equalTo(true));
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                    () -> preparation.prepare(sql, SESSION, backend));
            assertThat(sql, error.sqlState(), equalTo("0A000"));
            assertThat(sql, error.getMessage(), containsString("read only"));
        }
        verifyNoInteractions(backend);
    }

    @Test
    void refusesAStreamingViewThatReadsAFederatedTableBeforeTouchingTheStream() {
        preparation.prepare(CREATE, SESSION, backend);
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, SESSION.clusterKey(), "dev", "kds", null, ROLE));
        clearInvocations(backend);
        String view = "CREATE MATERIALIZED VIEW mv AS SELECT * FROM kds.events "
                + "WHERE EXISTS (SELECT 1 FROM apg.orders)";

        assertThat(preparation.handlesDdl(view, SESSION), equalTo(true));
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(view, SESSION, backend));

        assertThat(error.sqlState(), equalTo("0A000"));
        assertThat(error.getMessage(), containsString("apg.orders"));
        verifyNoInteractions(backend);
    }

    @Test
    void leavesLocalStatementsAlone() {
        preparation.prepare(CREATE, SESSION, backend);

        for (String sql : List.of("CREATE SEQUENCE public.ids", "SELECT * FROM public.orders",
                "CREATE TABLE public.copy AS SELECT * FROM public.orders", "ALTER SCHEMA public OWNER TO bob")) {
            assertThat(sql, preparation.prepare(sql, SESSION, backend), equalTo(false));
        }
    }

    @Test
    void refusesASchemaNameThePostgresBackendWouldTruncate() {
        String tooLong = "a".repeat(64);
        String multibyte = "\u00e9".repeat(32);

        for (String name : List.of(tooLong, multibyte)) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> preparation.prepare(
                    CREATE.replace("SCHEMA apg", "SCHEMA \"" + name + "\""), SESSION, backend));
            assertThat(error.sqlState(), equalTo("42622"));
        }
        verifyNoInteractions(backend);

        assertThat(preparation.prepare(CREATE.replace("SCHEMA apg", "SCHEMA " + "a".repeat(63)), SESSION, backend),
                equalTo(true));
    }

    @Test
    void refusesAnUnqualifiedNameTheSearchPathResolvesToTheSchema() {
        preparation.prepare(CREATE, SESSION, backend);
        when(backend.queryString(argThat(sql -> sql != null && sql.contains("current_schema"))))
                .thenReturn(Optional.of("apg"));

        for (String sql : List.of("SELECT * FROM orders", "CREATE TABLE t (id int)",
                "SELECT * INTO copy FROM public.orders")) {
            assertThat(sql, preparation.referencesExternal(sql, SESSION), equalTo(true));
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                    () -> preparation.prepare(sql, SESSION, backend));
            assertThat(sql, error.sqlState(), equalTo("0A000"));
            assertThat(sql, error.getMessage(), containsString("search_path"));
        }
    }

    @Test
    void asksTheBackendWhereUnqualifiedNamesGoOnlyWhenTheStatementHasSome() {
        preparation.prepare(CREATE, SESSION, backend);
        clearInvocations(backend);

        assertThat(preparation.prepare("SELECT * FROM public.orders", SESSION, backend), equalTo(false));
        verify(backend, never()).queryString(argThat(sql -> sql != null && sql.contains("current_schemas")));

        assertThat(preparation.prepare("SELECT * FROM orders o JOIN lines l ON l.id = o.id", SESSION, backend),
                equalTo(false));
        verify(backend).queryString(argThat(sql -> sql != null && sql.contains("current_schemas")
                && sql.contains("ARRAY[E'orders', E'lines']") && sql.contains("ARRAY[E'apg']")));
    }

    @Test
    void movesTheSchemasOfARenamedDatabase() {
        preparation.prepare(CREATE, SESSION, backend);
        SpectrumSession other = new SpectrumSession(ACCOUNT, SESSION.clusterKey(), "admin", List.of(), false);
        String rename = "ALTER DATABASE dev RENAME TO dw";

        assertThat(preparation.handlesDdl(rename, other), equalTo(true));
        assertThat(preparation.commandTag(rename), equalTo("ALTER DATABASE"));
        assertThat(preparation.prepare(rename, other, backend), equalTo(true));

        verify(backend).execute("ALTER DATABASE \"dev\" RENAME TO \"dw\"");
        assertThat(bound("apg").isPresent(), equalTo(false));
        FederatedSchemaBinding moved = federatedSchemas.find(ACCOUNT, SESSION.clusterKey(), "dw", "apg").orElseThrow();
        assertThat(moved.databaseName(), equalTo("dw"));
        assertThat(moved.federatedDatabase(), equalTo("orders"));
    }

    @Test
    void leavesTheRenameOfADatabaseWithoutFederatedSchemasToPostgres() {
        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(false));
    }

    @Test
    void keepsTheBindingWhenTheRenameFails() {
        preparation.prepare(CREATE, SESSION, backend);
        doThrow(new SpectrumReadException("55006", "database \"dev\" is being accessed by other users"))
                .when(backend).execute(argThat(sql -> sql.startsWith("ALTER DATABASE")));

        assertThrows(SpectrumReadException.class,
                () -> preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend));

        assertThat(bound("apg").isPresent(), equalTo(true));
    }

    @Test
    void doesNotBindASchemaWhoseClusterWasRemovedWhileItWasCreated() {
        when(backend.permitsCachePublication()).thenReturn(false);
        preparation.prepare(CREATE, SESSION, backend);

        preparation.forgetRuntime(ACCOUNT, SESSION.clusterKey());
        preparation.finishCycle(backend, true);

        assertThat(bound("apg").isPresent(), equalTo(false));
        preparation.prepare(CREATE, SESSION, backend);
        preparation.finishCycle(backend, true);
        assertThat(bound("apg").isPresent(), equalTo(true));
    }

    @Test
    void forgetsABindingWhoseLocalSchemaWasDroppedBehindItsBack() {
        preparation.prepare(CREATE, SESSION, backend);
        when(backend.queryString(SpectrumQueryPreparation.namespaceExistsSql("apg"))).thenReturn(Optional.empty());

        assertThat(preparation.prepare(CREATE, SESSION, backend), equalTo(true));

        verify(backend).execute(argThat(sql -> sql.contains("purge_external_schema(E'apg')")));
        assertThat(bound("apg").isPresent(), equalTo(true));
    }

    @Test
    void forgetsTheSchemasOfARemovedCluster() {
        preparation.prepare(CREATE, SESSION, backend);

        preparation.forgetRuntime(ACCOUNT, SESSION.clusterKey());

        assertThat(bound("apg").isPresent(), equalTo(false));
    }

    @Test
    void rejectsCreateViewOverFederatedPostgresSchema() {
        preparation.prepare(CREATE, SESSION, backend);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("CREATE VIEW public.v AS SELECT * FROM apg.orders", SESSION, backend));

        assertThat(error.sqlState(), equalTo("0A000"));
        assertThat(error.getMessage(), containsString("cannot be used in a view"));
        verifyNoInteractions(federatedMaterializer);
    }

    @Test
    void dropsInternalStagingTablesOnPlainDropSchemaRestrictAndNotOnCascade() {
        preparation.prepare(CREATE, SESSION, backend);
        when(federatedMaterializer.dropTableStatements(SESSION.clusterKey(), "dev", "apg"))
                .thenReturn(List.of("DROP TABLE IF EXISTS \"apg\".\"orders\" RESTRICT"));

        preparation.prepare("DROP SCHEMA apg", SESSION, backend);

        verify(backend).execute(argThat(sql -> sql.startsWith("DROP TABLE IF EXISTS \"apg\".\"orders\" RESTRICT; ")
                && sql.contains("DROP SCHEMA \"apg\" RESTRICT")));

        preparation.prepare(CREATE, SESSION, backend);
        preparation.prepare("DROP SCHEMA apg CASCADE", SESSION, backend);

        verify(backend).execute(argThat(sql -> sql.startsWith("DROP SCHEMA \"apg\" CASCADE; ")
                && sql.contains("purge_external_schema(E'apg')")));
    }

    @Test
    void rejectsUnqualifiedTruncateWhenSearchPathResolvesToFederatedSchema() {
        preparation.prepare(CREATE, SESSION, backend);
        when(backend.queryString(argThat(sql -> sql != null && sql.contains("ARRAY[E'orders']"))))
                .thenReturn(Optional.of("apg"));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("TRUNCATE orders", SESSION, backend));

        assertThat(error.sqlState(), equalTo("0A000"));
    }

    @Test
    void forwardsFinishCycleToFederatedMaterializer() {
        preparation.finishCycle(backend);
        verify(federatedMaterializer).finishCycle(backend);

        preparation.finishCycle(backend, true);
        verify(federatedMaterializer).finishCycle(backend, true);
    }

    @Test
    void rejectsNestedCopyExportWhenSearchPathResolvesToFederatedSchema() {
        preparation.prepare(CREATE, SESSION, backend);
        when(backend.queryString(argThat(sql -> sql != null && sql.contains("ARRAY[E'orders']"))))
                .thenReturn(Optional.of("apg"));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("COPY (SELECT * FROM orders) TO STDOUT", SESSION, backend));

        assertThat(error.sqlState(), equalTo("0A000"));
    }

    @Test
    void detectsNonTransactionalFederatedQueries() {
        preparation.prepare(CREATE, SESSION, backend);
        preparation.prepare(CREATE_MYSQL, SESSION, backend);

        assertThat(preparation.referencesFederatedTable(
                "SELECT * FROM apg.orders o JOIN apg.items i ON i.order_id = o.id", SESSION), equalTo(true));
        assertThat(preparation.referencesFederatedTable(
                "SET timezone = 'UTC'; SELECT * FROM apg.orders o JOIN apg.items i ON i.order_id = o.id", SESSION),
                equalTo(true));
        assertThat(preparation.referencesFederatedTable("DROP SCHEMA apg", SESSION), equalTo(false));
        assertThat(preparation.referencesFederatedTable(
                "BEGIN; SELECT * FROM apg.orders; COMMIT;", SESSION), equalTo(false));
        assertThat(preparation.referencesFederatedTable(
                "SELECT * FROM ams.customers", SESSION), equalTo(true));
        assertThat(preparation.referencesFederatedTable(
                "SELECT * FROM public.customers", SESSION), equalTo(false));
    }
}

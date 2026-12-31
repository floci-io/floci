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
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class SpectrumRenameDatabasePreparationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String CLUSTER = ACCOUNT + ":c";
    private static final String OTHER_CLUSTER = ACCOUNT + ":other";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final String SECRET = "arn:aws:secretsmanager:us-east-1:000000000000:secret:pg-AbCdEf";
    private static final String MSK_CLUSTER = "arn:aws:kafka:us-east-1:000000000000:cluster/demo/0123";
    private static final SpectrumSession SESSION = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), false);

    private ExternalCatalogRegistry catalogSchemas;
    private KinesisSchemaRegistry kinesisSchemas;
    private MskSchemaRegistry mskSchemas;
    private FederatedSchemaRegistry federatedSchemas;
    private ExternalFunctionRegistry functions;
    private ModelRegistry models;
    private KinesisViewRegistry kinesisViews;
    private MskViewRegistry mskViews;
    private ExternalTableMaterializer materializer;
    private BackendSql backend;
    private SpectrumQueryPreparation preparation;

    @BeforeEach
    void setUp() {
        catalogSchemas = new ExternalCatalogRegistry(
                AccountAwareStorageBackend.<ExternalSchemaBinding>inMemory(ACCOUNT));
        kinesisSchemas = new KinesisSchemaRegistry(
                AccountAwareStorageBackend.<KinesisSchemaBinding>inMemory(ACCOUNT));
        mskSchemas = new MskSchemaRegistry(AccountAwareStorageBackend.<MskSchemaBinding>inMemory(ACCOUNT));
        federatedSchemas = new FederatedSchemaRegistry(
                AccountAwareStorageBackend.<FederatedSchemaBinding>inMemory(ACCOUNT));
        functions = new ExternalFunctionRegistry(
                AccountAwareStorageBackend.<ExternalFunctionBinding>inMemory(ACCOUNT));
        models = new ModelRegistry(AccountAwareStorageBackend.<ModelBinding>inMemory(ACCOUNT));
        kinesisViews = new KinesisViewRegistry(AccountAwareStorageBackend.<KinesisViewBinding>inMemory(ACCOUNT));
        mskViews = new MskViewRegistry(AccountAwareStorageBackend.<MskViewBinding>inMemory(ACCOUNT));
        materializer = mock(ExternalTableMaterializer.class);
        backend = mock(BackendSql.class);
        when(backend.permitsCachePublication()).thenReturn(true);

        ExternalMetadataWriter metadata = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)),
                JacksonConfig.jsonMapper());
        KinesisStreamingViews kViews = new KinesisStreamingViews(kinesisViews, null, null, null, null,
                Clock.systemUTC());
        MskStreamingViews mViews = new MskStreamingViews(mskViews, null, null, null, null, Clock.systemUTC());
        preparation = new SpectrumQueryPreparation(catalogSchemas, kinesisSchemas, mskSchemas, federatedSchemas,
                functions, LambdaUdfEvaluatorFixtures.evaluator(functions, models),
                materializer, new ExternalStatementParser(), UncheckedGlueCatalog.of(mock(GlueService.class)), metadata,
                new ExternalCatalogLocks(), kViews, mViews, (accountId, clusterIdentifier) -> null,
                (statement, session, sql) -> { });
    }

    @Test
    void movesDataCatalogBindingsAndRenamesMaterializedDatabase() {
        catalogSchemas.bind(new ExternalSchemaBinding(ACCOUNT, CLUSTER, "dev", "ext_glue", "lake", ROLE));

        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(true));
        assertThat(preparation.commandTag("ALTER DATABASE dev RENAME TO dw"), equalTo("ALTER DATABASE"));
        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        verify(backend).execute("ALTER DATABASE \"dev\" RENAME TO \"dw\"");
        verify(materializer).renameDatabase(CLUSTER, "dev", "dw", Map.of());
        assertThat(catalogSchemas.find(ACCOUNT, CLUSTER, "dev", "ext_glue").isPresent(), equalTo(false));
        ExternalSchemaBinding moved = catalogSchemas.find(ACCOUNT, CLUSTER, "dw", "ext_glue").orElseThrow();
        assertThat(moved.databaseName(), equalTo("dw"));
        assertThat(moved.glueDatabase(), equalTo("lake"));
    }

    @Test
    void movesKinesisSchemaAndStreamingViewBindings() {
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dev", "kds", "us-east-1", ROLE));
        kinesisViews.bind(new KinesisViewBinding(ACCOUNT, CLUSTER, "dev", "public", "clicks_mv", "kds", "clicks",
                "SELECT * FROM kds.clicks", Map.of("shard-0", "10")));

        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(true));
        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dev", "kds").isPresent(), equalTo(false));
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dw", "kds").orElseThrow().region(), equalTo("us-east-1"));
        assertThat(kinesisViews.list(ACCOUNT, CLUSTER, "dev"), empty());
        KinesisViewBinding movedView = kinesisViews
                .find(ACCOUNT, CLUSTER, "dw", KinesisViewBinding.nameOf("public", "clicks_mv"))
                .orElseThrow();
        assertThat(movedView.databaseName(), equalTo("dw"));
        assertThat(movedView.checkpoints(), equalTo(Map.of("shard-0", "10")));
    }

    @Test
    void movesMskSchemaAndStreamingViewBindings() {
        mskSchemas.bind(new MskSchemaBinding(ACCOUNT, CLUSTER, "dev", "msk", ROLE, "IAM", MSK_CLUSTER));
        mskViews.bind(new MskViewBinding(ACCOUNT, CLUSTER, "dev", "public", "orders_mv", "msk", "orders",
                "SELECT * FROM msk.orders", Map.of("0", 42L)));

        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(true));
        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        assertThat(mskSchemas.find(ACCOUNT, CLUSTER, "dev", "msk").isPresent(), equalTo(false));
        assertThat(mskSchemas.find(ACCOUNT, CLUSTER, "dw", "msk").orElseThrow().clusterArn(), equalTo(MSK_CLUSTER));
        assertThat(mskViews.list(ACCOUNT, CLUSTER, "dev"), empty());
        MskViewBinding movedView = mskViews
                .find(ACCOUNT, CLUSTER, "dw", MskViewBinding.nameOf("public", "orders_mv"))
                .orElseThrow();
        assertThat(movedView.databaseName(), equalTo("dw"));
        assertThat(movedView.checkpoints(), equalTo(Map.of("0", 42L)));
    }

    @Test
    void movesExternalFunctionBindings() {
        functions.bind(new ExternalFunctionBinding(ACCOUNT, CLUSTER, "dev", "public", "f_double",
                List.of("integer"), "integer", "VOLATILE", "double-fn", ROLE, 1000L, 100, 1024L));

        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(true));
        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        assertThat(functions.list(ACCOUNT, CLUSTER, "dev"), empty());
        ExternalFunctionBinding moved = functions
                .find(ACCOUNT, CLUSTER, "dw",
                        ExternalFunctionBinding.nameOf("public", "f_double", List.of("integer")))
                .orElseThrow();
        assertThat(moved.databaseName(), equalTo("dw"));
        assertThat(moved.lambdaFunction(), equalTo("double-fn"));
    }

    @Test
    void movesModelBindings() {
        models.bind(new ModelBinding(ACCOUNT, CLUSTER, "dev", "public", "churn", "predict_churn",
                List.of("integer"), "integer", "churn-ep", null, ROLE, 100, "admin", "2026-12-26 00:00:00"));

        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(true));
        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        assertThat(models.list(ACCOUNT, CLUSTER, "dev"), empty());
        ModelBinding moved = models.find(ACCOUNT, CLUSTER, "dw", ModelBinding.modelKey("public", "churn"))
                .orElseThrow();
        assertThat(moved.databaseName(), equalTo("dw"));
        assertThat(moved.endpointName(), equalTo("churn-ep"));
    }

    @Test
    void movesAllKindsTogetherWithoutTouchingOtherDatabasesClustersOrAccounts() {
        catalogSchemas.bind(new ExternalSchemaBinding(ACCOUNT, CLUSTER, "dev", "ext_glue", "lake", ROLE));
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dev", "kds", null, ROLE));
        mskSchemas.bind(new MskSchemaBinding(ACCOUNT, CLUSTER, "dev", "msk", ROLE, "NONE", MSK_CLUSTER));
        federatedSchemas.bind(new FederatedSchemaBinding(ACCOUNT, CLUSTER, "dev", "apg", FederatedEngine.POSTGRES,
                "orders", "sales", "db.example.com", 5432, ROLE, SECRET));

        // Unrelated bindings that must stay put
        catalogSchemas.bind(new ExternalSchemaBinding(ACCOUNT, CLUSTER, "other_db", "ext_glue", "lake", ROLE));
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, OTHER_CLUSTER, "dev", "kds", null, ROLE));
        mskSchemas.bind(new MskSchemaBinding(OTHER_ACCOUNT, CLUSTER, "dev", "msk", ROLE, "NONE", MSK_CLUSTER));

        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        assertThat(catalogSchemas.find(ACCOUNT, CLUSTER, "dw", "ext_glue").isPresent(), equalTo(true));
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dw", "kds").isPresent(), equalTo(true));
        assertThat(mskSchemas.find(ACCOUNT, CLUSTER, "dw", "msk").isPresent(), equalTo(true));
        assertThat(federatedSchemas.find(ACCOUNT, CLUSTER, "dw", "apg").isPresent(), equalTo(true));

        assertThat(catalogSchemas.find(ACCOUNT, CLUSTER, "other_db", "ext_glue").isPresent(), equalTo(true));
        assertThat(kinesisSchemas.find(ACCOUNT, OTHER_CLUSTER, "dev", "kds").isPresent(), equalTo(true));
        assertThat(mskSchemas.find(OTHER_ACCOUNT, CLUSTER, "dev", "msk").isPresent(), equalTo(true));
    }

    @Test
    void keepsEveryBindingWhenBackendRenameFails() {
        catalogSchemas.bind(new ExternalSchemaBinding(ACCOUNT, CLUSTER, "dev", "ext_glue", "lake", ROLE));
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dev", "kds", null, ROLE));
        mskSchemas.bind(new MskSchemaBinding(ACCOUNT, CLUSTER, "dev", "msk", ROLE, "NONE", MSK_CLUSTER));
        doThrow(new SpectrumReadException("55006", "database \"dev\" is being accessed by other users"))
                .when(backend).execute(argThat(sql -> sql.startsWith("ALTER DATABASE")));

        assertThrows(SpectrumReadException.class,
                () -> preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend));

        assertThat(catalogSchemas.find(ACCOUNT, CLUSTER, "dev", "ext_glue").isPresent(), equalTo(true));
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dev", "kds").isPresent(), equalTo(true));
        assertThat(mskSchemas.find(ACCOUNT, CLUSTER, "dev", "msk").isPresent(), equalTo(true));
        verify(materializer, never()).renameDatabase(CLUSTER, "dev", "dw", Map.of());
    }

    @Test
    void refusesRenameInsideATransaction() {
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dev", "kds", null, ROLE));
        SpectrumSession inTx = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), true);

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("ALTER DATABASE dev RENAME TO dw", inTx, backend));

        assertThat(error.sqlState(), equalTo("25001"));
        verifyNoInteractions(backend);
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dev", "kds").isPresent(), equalTo(true));
    }

    @Test
    void leavesDatabaseWithoutAnyBindingsToPostgres() {
        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(false));
    }

    @Test
    void sameNameRenameIsANoOp() {
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dev", "kds", null, ROLE));

        kinesisSchemas.renameDatabase(ACCOUNT, CLUSTER, "dev", "dev");

        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dev", "kds").isPresent(), equalTo(true));
    }

    @Test
    void truncatesOverlongAndMultibyteDatabaseNamesToSixtyThreeBytes() {
        // 62 ASCII 'a' + 2-byte 'é' = 64 UTF-8 bytes -> truncates before 'é' to 62 'a'
        String truncatedSource = "a".repeat(62);
        String overlongSource = truncatedSource + "é" + "x".repeat(5);
        String truncatedTarget = "b".repeat(63);
        String overlongTarget = truncatedTarget + "extra";

        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, truncatedSource, "kds", null, ROLE));
        String sql = "ALTER DATABASE \"" + overlongSource + "\" RENAME TO \"" + overlongTarget + "\"";

        assertThat(preparation.handlesDdl(sql, SESSION), equalTo(true));
        assertThat(preparation.prepare(sql, SESSION, backend), equalTo(true));

        verify(backend).execute("ALTER DATABASE \"" + truncatedSource + "\" RENAME TO \"" + truncatedTarget + "\"");
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, truncatedSource, "kds").isPresent(), equalTo(false));
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, truncatedTarget, "kds").isPresent(), equalTo(true));
    }

    @Test
    void preservesMskViewConsumerGroupAcrossMultipleRenames() {
        MskViewBinding initial = new MskViewBinding(ACCOUNT, CLUSTER, "dev", "public", "orders_mv", "msk", "orders",
                "SELECT * FROM msk.orders", Map.of("0", 42L));
        String expectedGroup = MskStreamingViews.groupOf(initial);
        mskViews.bind(initial);

        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));
        MskViewBinding afterFirst = mskViews
                .find(ACCOUNT, CLUSTER, "dw", MskViewBinding.nameOf("public", "orders_mv"))
                .orElseThrow();
        assertThat(MskStreamingViews.groupOf(afterFirst), equalTo(expectedGroup));

        assertThat(preparation.prepare("ALTER DATABASE dw RENAME TO analytics",
                new SpectrumSession(ACCOUNT, CLUSTER, "dw", List.of(), false), backend), equalTo(true));
        MskViewBinding afterSecond = mskViews
                .find(ACCOUNT, CLUSTER, "analytics", MskViewBinding.nameOf("public", "orders_mv"))
                .orElseThrow();
        assertThat(MskStreamingViews.groupOf(afterSecond), equalTo(expectedGroup));
    }

    @Test
    void clearsStaleDestinationBindingsOnSuccessfulRenameAndPreservesThemOnFailure() {
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dev", "kds", null, ROLE));
        // Stale bindings left under target "dw" from a previously dropped database, including in a registry
        // where "dev" has no bindings of its own.
        catalogSchemas.bind(new ExternalSchemaBinding(ACCOUNT, CLUSTER, "dw", "stale_glue", "old_lake", ROLE));
        mskSchemas.bind(new MskSchemaBinding(ACCOUNT, CLUSTER, "dw", "stale_msk", ROLE, "NONE", MSK_CLUSTER));

        doThrow(new SpectrumReadException("55006", "database \"dev\" is being accessed by other users"))
                .when(backend).execute("ALTER DATABASE \"dev\" RENAME TO \"dw\"");

        assertThrows(SpectrumReadException.class,
                () -> preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend));
        assertThat(catalogSchemas.find(ACCOUNT, CLUSTER, "dw", "stale_glue").isPresent(), equalTo(true));
        assertThat(mskSchemas.find(ACCOUNT, CLUSTER, "dw", "stale_msk").isPresent(), equalTo(true));

        reset(backend);
        when(backend.permitsCachePublication()).thenReturn(true);
        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));
        assertThat(catalogSchemas.find(ACCOUNT, CLUSTER, "dw", "stale_glue").isPresent(), equalTo(false));
        assertThat(mskSchemas.find(ACCOUNT, CLUSTER, "dw", "stale_msk").isPresent(), equalTo(false));
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dw", "kds").isPresent(), equalTo(true));
    }

    @Test
    void preservesFreshBindingCreatedInTargetDatabaseDuringRename() {
        catalogSchemas.bind(new ExternalSchemaBinding(ACCOUNT, CLUSTER, "dev", "ext_glue", "lake", ROLE));
        // Pre-existing stale binding at "dw" before the rename begins.
        kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dw", "stale_kds", null, ROLE));

        // Simulate another connection opening "dw" right after PostgreSQL executes ALTER DATABASE and creating
        // a brand-new Kinesis schema before renameDatabaseBindings reaches kinesisSchemas.
        doAnswer(invocation -> {
            kinesisSchemas.bind(new KinesisSchemaBinding(ACCOUNT, CLUSTER, "dw", "fresh_kds", "us-west-2", ROLE));
            return null;
        }).when(backend).execute("ALTER DATABASE \"dev\" RENAME TO \"dw\"");

        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        assertThat(catalogSchemas.find(ACCOUNT, CLUSTER, "dw", "ext_glue").isPresent(), equalTo(true));
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dw", "stale_kds").isPresent(), equalTo(false));
        assertThat(kinesisSchemas.find(ACCOUNT, CLUSTER, "dw", "fresh_kds").orElseThrow().region(),
                equalTo("us-west-2"));
    }
}

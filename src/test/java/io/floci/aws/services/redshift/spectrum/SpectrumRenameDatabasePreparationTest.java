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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        kinesisViews = new KinesisViewRegistry(AccountAwareStorageBackend.<KinesisViewBinding>inMemory(ACCOUNT));
        mskViews = new MskViewRegistry(AccountAwareStorageBackend.<MskViewBinding>inMemory(ACCOUNT));
        materializer = mock(ExternalTableMaterializer.class);
        backend = mock(BackendSql.class);
        when(backend.permitsCachePublication()).thenReturn(true);

        ExternalMetadataWriter metadata = new ExternalMetadataWriter(mock(GlueService.class),
                JacksonConfig.jsonMapper());
        KinesisStreamingViews kViews = new KinesisStreamingViews(kinesisViews, null, null, null, Clock.systemUTC());
        MskStreamingViews mViews = new MskStreamingViews(mskViews, null, null, null, null, Clock.systemUTC());
        preparation = new SpectrumQueryPreparation(catalogSchemas, kinesisSchemas, mskSchemas, federatedSchemas,
                functions, new LambdaUdfEvaluator(functions, new LambdaUdfInvoker(null, null, null, null, null, null)),
                materializer, new ExternalStatementParser(), mock(GlueService.class), metadata,
                new ExternalCatalogLocks(), kViews, mViews, (accountId, clusterIdentifier) -> null,
                (statement, session, sql) -> { });
    }

    @Test
    void movesDataCatalogBindingsAndForgetsMaterializedSchemas() {
        catalogSchemas.bind(new ExternalSchemaBinding(ACCOUNT, CLUSTER, "dev", "ext_glue", "lake", ROLE));

        assertThat(preparation.handlesDdl("ALTER DATABASE dev RENAME TO dw", SESSION), equalTo(true));
        assertThat(preparation.commandTag("ALTER DATABASE dev RENAME TO dw"), equalTo("ALTER DATABASE"));
        assertThat(preparation.prepare("ALTER DATABASE dev RENAME TO dw", SESSION, backend), equalTo(true));

        verify(backend).execute("ALTER DATABASE \"dev\" RENAME TO \"dw\"");
        verify(materializer).forgetSchema(CLUSTER, "dev", "ext_glue");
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
        verify(materializer, never()).forgetSchema(CLUSTER, "dev", "ext_glue");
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
}

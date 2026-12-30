package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.glue.GlueService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class RedshiftMlDdlPreparationTest {

    private static final String DEFAULT_ROLE = "arn:aws:iam::000000000000:role/default-ml";

    private ModelRegistry models;
    private ExternalFunctionRegistry functions;
    private List<String> executedSql;
    private Set<String> accessibleSchemas;
    private Consumer<String> executeHook;
    private String defaultRole;
    private ExternalMetadataWriter metadata;
    private SpectrumQueryPreparation preparation;
    private SpectrumSession session;
    private BackendSql backend;

    @BeforeEach
    void setUp() {
        models = new ModelRegistry(AccountAwareStorageBackend.inMemory("000000000000"));
        functions = new ExternalFunctionRegistry(AccountAwareStorageBackend.inMemory("000000000000"));
        executedSql = new ArrayList<>();
        accessibleSchemas = new HashSet<>(Set.of("public", "analytics"));
        executeHook = sql -> { };
        defaultRole = DEFAULT_ROLE;
        ExternalStatementParser parser = new ExternalStatementParser();
        metadata = new ExternalMetadataWriter(UncheckedGlueCatalog.of(mock(GlueService.class)), new ObjectMapper());
        LambdaUdfEvaluator evaluator = LambdaUdfEvaluatorFixtures.evaluator(functions, models);
        preparation = new SpectrumQueryPreparation(
                new ExternalCatalogRegistry(AccountAwareStorageBackend.inMemory("000000000000")),
                new KinesisSchemaRegistry(AccountAwareStorageBackend.inMemory("000000000000")),
                new MskSchemaRegistry(AccountAwareStorageBackend.inMemory("000000000000")),
                new FederatedSchemaRegistry(AccountAwareStorageBackend.inMemory("000000000000")),
                functions, models, evaluator, mock(ExternalTableMaterializer.class),
                FederatedMaterializer.unconfigured(), parser, null, metadata,
                new ExternalCatalogLocks(), KinesisStreamingViews.inMemory(), MskStreamingViews.inMemory(),
                (acc, id) -> "us-east-1",
                (acc, id) -> defaultRole,
                (stmt, s, b) -> {
                    throw new SpectrumSqlException("0A000", "unsupported");
                });
        session = new SpectrumSession("000000000000", "c1", "dev", List.of(), false);
        backend = new BackendSql() {
            @Override
            public void execute(String sql) {
                executeHook.accept(sql);
                executedSql.add(sql);
            }

            @Override
            public long copyIn(String sql, InputStream data) {
                executedSql.add(sql);
                return 0L;
            }

            @Override
            public List<List<String>> queryRows(String sql) {
                if (sql.contains("has_schema_privilege")) {
                    List<List<String>> rows = new ArrayList<>();
                    for (String schema : accessibleSchemas) {
                        if (sql.contains("E'" + schema + "'") || sql.contains("'" + schema + "'")) {
                            rows.add(List.of(schema));
                        }
                    }
                    return rows;
                }
                return List.of();
            }

            @Override
            public Optional<String> queryString(String sql) {
                if (sql.equals(SpectrumQueryPreparation.CURRENT_SCHEMA_SQL)) {
                    return Optional.of("public");
                }
                if (sql.equals(LambdaUdfEvaluator.CURRENT_USER_SQL)) {
                    return Optional.of("alice");
                }
                if (sql.contains("has_schema_privilege")) {
                    for (String schema : accessibleSchemas) {
                        if (sql.endsWith("E'" + schema + "'") || sql.endsWith("'" + schema + "'")) {
                            return Optional.of("t");
                        }
                    }
                    return Optional.of("f");
                }
                return Optional.empty();
            }
        };
    }

    @Test
    void queriesReferenceThePredictionFunctionFromCreateModelUntilDropModel() {
        String query = "SELECT predict_churn(age) FROM users";
        assertFalse(preparation.referencesExternal(query, session));

        preparation.prepare("CREATE MODEL churn FUNCTION predict_churn (int) RETURNS int SAGEMAKER 'churn-ep' "
                + "IAM_ROLE default", session, backend);
        assertTrue(preparation.referencesExternalFunction(query, session));
        assertTrue(preparation.referencesExternal(query, session));

        preparation.prepare("DROP MODEL churn", session, backend);
        assertFalse(preparation.referencesExternal(query, session));
    }

    @Test
    void refusesModelDdlInsideATransaction() {
        preparation.prepare("CREATE MODEL analytics.churn FUNCTION predict_churn (int) RETURNS int "
                + "SAGEMAKER 'churn-ep' IAM_ROLE default", session, backend);
        SpectrumSession inTransaction = new SpectrumSession("000000000000", "c1", "dev", List.of(), true);
        executedSql.clear();

        for (String sql : List.of(
                "CREATE MODEL other FUNCTION predict_other (int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default",
                "DROP MODEL analytics.churn",
                "DROP SCHEMA analytics CASCADE")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                    () -> preparation.prepare(sql, inTransaction, backend), sql);
            assertEquals("25001", error.sqlState(), sql);
        }

        assertEquals(List.of(), executedSql);
        assertTrue(models.findModel(session, "analytics", "churn").isPresent());
        assertTrue(models.findModel(session, "public", "other").isEmpty());
    }

    @Test
    void forgetsTheModelsOfADeletedClusterOnly() {
        SpectrumSession other = new SpectrumSession("000000000000", "c2", "dev", List.of(), false);
        for (SpectrumSession cluster : List.of(session, other)) {
            preparation.prepare("CREATE MODEL churn FUNCTION predict_churn (int) RETURNS int SAGEMAKER 'churn-ep' "
                    + "IAM_ROLE default", cluster, backend);
        }

        preparation.forgetRuntime("000000000000", "c1");

        assertTrue(models.findModel(session, "public", "churn").isEmpty());
        assertTrue(models.findModel(other, "public", "churn").isPresent());
    }

    @Test
    void createShowAndDropModelLifecycle() {
        String createSql = """
                CREATE MODEL churn
                FUNCTION predict_churn (int)
                RETURNS SUPER
                SAGEMAKER 'churn-ep'
                IAM_ROLE default
                SETTINGS (MAX_BATCH_ROWS 1)
                """;
        assertTrue(preparation.handlesDdl(createSql, session, backend));
        assertEquals("CREATE MODEL", preparation.commandTag(createSql));
        assertTrue(preparation.prepare(createSql, session, backend));

        ModelBinding saved = models.findModel(session, "public", "churn").orElseThrow();
        assertEquals(DEFAULT_ROLE, saved.iamRoleArn());
        assertEquals("alice", saved.owner());
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("v_result::jsonb::pg_catalog.super")));
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("floci_internal.upsert_ml_model")
                && s.contains("'Model is Ready', 'READY', 0")));

        String showAll = preparation.rewriteShowModel("SHOW MODEL ALL", session, backend).orElseThrow();
        assertTrue(showAll.contains("E'public', E'churn'"));

        String showOne = preparation.rewriteShowModel("SHOW MODEL churn", session, backend).orElseThrow();
        assertTrue(showOne.contains("E'Schema Name', E'public'"));
        assertTrue(showOne.contains("E'Model State', E'READY'"));
        assertTrue(showOne.contains("E'SageMaker Endpoint', E'churn-ep'"));
        assertTrue(showOne.contains("E'Inference Type', E'Remote'"));

        SpectrumSqlException dropFn = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("DROP FUNCTION public.predict_churn(int)", session, backend));
        assertEquals("0A000", dropFn.sqlState());

        executedSql.clear();
        assertTrue(preparation.prepare("DROP MODEL churn", session, backend));
        assertTrue(models.findModel(session, "public", "churn").isEmpty());
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("DROP FUNCTION IF EXISTS")));
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("floci_internal.delete_ml_model")));

        assertTrue(preparation.prepare("DROP MODEL IF EXISTS churn", session, backend));
        SpectrumSqlException missing = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("DROP MODEL churn", session, backend));
        assertEquals("42704", missing.sqlState());
    }

    @Test
    void rejectsDefaultRoleWhenClusterHasNone() {
        defaultRole = null;
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> preparation.prepare(
                "CREATE MODEL m FUNCTION f(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default", session, backend));
        assertEquals("22023", error.sqlState());
    }

    @Test
    void rejectsDuplicateModelAndDuplicateFunction() {
        assertTrue(preparation.prepare(
                "CREATE MODEL m1 FUNCTION f1(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default", session, backend));

        SpectrumSqlException dupModel = assertThrows(SpectrumSqlException.class, () -> preparation.prepare(
                "CREATE MODEL m1 FUNCTION f2(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default", session, backend));
        assertEquals("42710", dupModel.sqlState());

        SpectrumSqlException dupFn = assertThrows(SpectrumSqlException.class, () -> preparation.prepare(
                "CREATE MODEL m2 FUNCTION f1(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default", session, backend));
        assertEquals("42723", dupFn.sqlState());
    }

    @Test
    void protectsModelFunctionWithQualifiedSuperArgument() {
        assertTrue(preparation.prepare("""
                CREATE MODEL llm
                FUNCTION predict (pg_catalog.super)
                RETURNS SUPER
                SAGEMAKER 'llm-ep'
                IAM_ROLE default
                SETTINGS (MAX_BATCH_ROWS 1)
                """, session, backend));

        SpectrumSqlException dropPlain = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("DROP FUNCTION public.predict(super)", session, backend));
        assertEquals("0A000", dropPlain.sqlState());

        SpectrumSqlException dropQualified = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare("DROP FUNCTION public.predict(pg_catalog.super)", session, backend));
        assertEquals("0A000", dropQualified.sqlState());
    }

    @Test
    void enforcesSchemaPrivilegesInShowModel() {
        accessibleSchemas.add("secret");
        assertTrue(preparation.prepare(
                "CREATE MODEL public.pub_m FUNCTION f_pub(int) RETURNS int SAGEMAKER 'ep-1' IAM_ROLE default",
                session, backend));
        assertTrue(preparation.prepare(
                "CREATE MODEL secret.sec_m FUNCTION f_sec(int) RETURNS int SAGEMAKER 'ep-2' IAM_ROLE default",
                session, backend));

        accessibleSchemas.remove("secret");
        String showAll = preparation.rewriteShowModel("SHOW MODEL ALL", session, backend).orElseThrow();
        assertTrue(showAll.contains("pub_m"));
        assertTrue(!showAll.contains("sec_m"));

        SpectrumSqlException deniedExisting = assertThrows(SpectrumSqlException.class,
                () -> preparation.rewriteShowModel("SHOW MODEL secret.sec_m", session, backend));
        assertEquals("42501", deniedExisting.sqlState());

        SpectrumSqlException deniedMissing = assertThrows(SpectrumSqlException.class,
                () -> preparation.rewriteShowModel("SHOW MODEL secret.nonexistent", session, backend));
        assertEquals("42501", deniedMissing.sqlState());
    }

    @Test
    void dropSchemaCleansUpModelsOnlyWhenDropSucceeds() {
        assertTrue(preparation.prepare(
                "CREATE MODEL analytics.m1 FUNCTION f1(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default",
                session, backend));
        assertTrue(preparation.handlesDdl("DROP SCHEMA analytics RESTRICT", session, backend));

        executeHook = sql -> {
            if (sql.contains("DROP SCHEMA") && sql.contains("RESTRICT")) {
                throw new SpectrumReadException("2BP01", "cannot drop schema analytics because other objects depend on it");
            }
        };
        SpectrumReadException restrictError = assertThrows(SpectrumReadException.class,
                () -> preparation.prepare("DROP SCHEMA analytics RESTRICT", session, backend));
        assertEquals("2BP01", restrictError.sqlState());
        assertTrue(models.findModel(session, "analytics", "m1").isPresent());

        executeHook = sql -> { };
        executedSql.clear();
        assertTrue(preparation.prepare("DROP SCHEMA analytics CASCADE", session, backend));
        assertTrue(models.findModel(session, "analytics", "m1").isEmpty());
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("floci_internal.delete_ml_models_in_schema")));
    }

    @Test
    void failedDropModelKeepsBindingInRegistry() {
        assertTrue(preparation.prepare(
                "CREATE MODEL public.m1 FUNCTION f1(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default",
                session, backend));

        executeHook = sql -> {
            throw new SpectrumReadException("42883", "function floci_internal.delete_ml_model does not exist");
        };
        SpectrumReadException error = assertThrows(SpectrumReadException.class,
                () -> preparation.prepare("DROP MODEL public.m1", session, backend));
        assertEquals("42883", error.sqlState());
        assertTrue(models.findModel(session, "public", "m1").isPresent());
    }

    @Test
    void storesAndDisplaysMultiModelEndpointName() {
        String createSql = """
                CREATE MODEL fraud
                FUNCTION score_fraud (int)
                RETURNS int
                SAGEMAKER 'multi-ep':'fraud.tar.gz'
                IAM_ROLE default
                """;
        assertTrue(preparation.prepare(createSql, session, backend));

        ModelBinding saved = models.findModel(session, "public", "fraud").orElseThrow();
        assertEquals("multi-ep", saved.endpointName());
        assertEquals("fraud.tar.gz", saved.endpointModelName());

        String showOne = preparation.rewriteShowModel("SHOW MODEL fraud", session, backend).orElseThrow();
        assertTrue(showOne.contains("E'SageMaker Endpoint', E'multi-ep:fraud.tar.gz'"));
    }

    @Test
    void concurrentCreateModelBindsOnlyOnce() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger duplicates = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Runnable task = () -> {
                try {
                    start.await();
                    preparation.prepare(
                            "CREATE MODEL public.racy FUNCTION f_racy(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default",
                            session, backend);
                    successes.incrementAndGet();
                } catch (SpectrumSqlException e) {
                    if ("42710".equals(e.sqlState())) {
                        duplicates.incrementAndGet();
                    } else {
                        throw e;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            };
            Future<?> f1 = pool.submit(task);
            Future<?> f2 = pool.submit(task);
            start.countDown();
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, successes.get());
        assertEquals(1, duplicates.get());
    }
}

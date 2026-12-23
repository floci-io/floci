package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class RedshiftMlDdlPreparationTest {

    private static final String DEFAULT_ROLE = "arn:aws:iam::000000000000:role/default-ml";

    private ModelRegistry models;
    private ExternalFunctionRegistry functions;
    private List<String> executedSql;
    private String defaultRole;
    private SpectrumQueryPreparation preparation;
    private SpectrumSession session;
    private BackendSql backend;

    @BeforeEach
    void setUp() {
        models = new ModelRegistry(AccountAwareStorageBackend.inMemory("000000000000"));
        functions = new ExternalFunctionRegistry(AccountAwareStorageBackend.inMemory("000000000000"));
        executedSql = new ArrayList<>();
        defaultRole = DEFAULT_ROLE;
        ExternalStatementParser parser = new ExternalStatementParser();
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(null, new ObjectMapper());
        LambdaUdfEvaluator evaluator = new LambdaUdfEvaluator(functions,
                new LambdaUdfInvoker(null, null, null, null, null, null));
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
                executedSql.add(sql);
            }

            @Override
            public long copyIn(String sql, InputStream data) {
                executedSql.add(sql);
                return 0L;
            }

            @Override
            public List<List<String>> queryRows(String sql) {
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
                return Optional.empty();
            }
        };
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
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("floci_internal.upsert_ml_model")));

        String showAll = preparation.rewriteShowModel("SHOW MODEL ALL", session, backend).orElseThrow();
        assertTrue(showAll.contains("E'public', E'churn'"));

        String showOne = preparation.rewriteShowModel("SHOW MODEL churn", session, backend).orElseThrow();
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
}

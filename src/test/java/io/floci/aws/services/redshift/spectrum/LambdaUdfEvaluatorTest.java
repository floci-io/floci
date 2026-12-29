package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.InOrder;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaUdfEvaluatorTest {
    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = ACCOUNT + ":c";
    private static final String ROLE = "arn:aws:iam::000000000000:role/UdfRole";
    private static final SpectrumSession SESSION = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), false);
    /** {@code SESSION} as the statement runs it, for the user the backend names. */
    private static final SpectrumSession RUNNING = SESSION.withDatabaseUser("alice");
    private static final ExternalFunctionBinding SUM = new ExternalFunctionBinding(
            ACCOUNT, CLUSTER, "dev", "public", "exfunc_sum", List.of("integer", "integer"), "integer",
            "VOLATILE", "lambda_sum", ROLE, 20_000, Integer.MAX_VALUE, 5L * 1024 * 1024);
    private static final ExternalFunctionBinding DOUBLE = new ExternalFunctionBinding(
            ACCOUNT, CLUSTER, "dev", "public", "exfunc_double", List.of("integer"), "integer",
            "STABLE", "lambda_double", ROLE, 20_000, Integer.MAX_VALUE, 5L * 1024 * 1024);

    private static final String SUPER = "pg_catalog.super";
    private static final ModelBinding CHURN = model("churn", "predict_churn", List.of("integer", "integer"),
            "integer", Integer.MAX_VALUE);
    private static final ModelBinding EMBED = model("embed", "predict_embed", List.of(SUPER), SUPER, 10);

    private ExternalFunctionRegistry functions;
    private ModelRegistry models;
    private LambdaUdfInvoker invoker;
    private RedshiftMlInvoker mlInvoker;
    private BackendSql backend;
    private LambdaUdfEvaluator evaluator;

    @BeforeEach
    void setUp() {
        functions = new ExternalFunctionRegistry(AccountAwareStorageBackend.<ExternalFunctionBinding>inMemory(ACCOUNT));
        functions.replace(SUM);
        models = new ModelRegistry(AccountAwareStorageBackend.<ModelBinding>inMemory(ACCOUNT));
        invoker = mock(LambdaUdfInvoker.class);
        mlInvoker = mock(RedshiftMlInvoker.class);
        backend = mock(BackendSql.class);
        when(backend.queryString(LambdaUdfEvaluator.CURRENT_USER_SQL)).thenReturn(Optional.of("alice"));
        evaluator = new LambdaUdfEvaluator(functions, models, invoker, mlInvoker);
    }

    private static ModelBinding model(String name, String function, List<String> arguments, String returns,
                                      int maxBatchRows) {
        return new ModelBinding(ACCOUNT, CLUSTER, "dev", "public", name, function, arguments, returns,
                name + "-endpoint", null, ROLE, maxBatchRows, "alice", "2026-12-26 00:00:00");
    }

    @Test
    void rejectsNullInvokerAtConstruction() {
        assertThrows(NullPointerException.class, () -> new LambdaUdfEvaluator(functions, models, null, mlInvoker));
        assertThrows(NullPointerException.class, () -> new LambdaUdfEvaluator(functions, models, invoker, null));
    }

    @Test
    void detectsPredictionFunctionCallsAndNotModelNames() {
        assertThat(evaluator.referencesExternalFunction("SELECT predict_churn(1, 2)", SESSION), equalTo(false));

        models.bind(CHURN);

        assertThat(evaluator.referencesExternalFunction("SELECT predict_churn(1, 2)", SESSION), equalTo(true));
        assertThat(evaluator.referencesExternalFunction(
                "WITH s AS (SELECT public.PREDICT_CHURN(a, b) p FROM t) SELECT p FROM s", SESSION), equalTo(true));
        assertThat(evaluator.referencesExternalFunction(
                "CREATE TABLE scores AS SELECT predict_churn(a, b) p FROM t", SESSION), equalTo(true));
        assertThat(evaluator.referencesExternalFunction("SELECT exfunc_sum(1, 2)", SESSION), equalTo(true));
        assertThat(evaluator.referencesExternalFunction("SELECT predict_churn(1)", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT other.predict_churn(1, 2)", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT churn(1, 2)", SESSION), equalTo(false));
    }

    @Test
    void invokesTheModelEndpointAndCachesSuperResults() {
        models.bind(EMBED);
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(
                        List.of(EMBED.functionSignatureKey(), "[\"{\\\"text\\\": \\\"it's\\\"}\"]"),
                        List.of(EMBED.functionSignatureKey(), "[null]")))
                .thenReturn(List.of());
        when(mlInvoker.invoke(eq(EMBED), eq(RUNNING), eq("us-east-1"),
                eq(List.of(List.of("{\"text\": \"it's\"}"), Arrays.asList((String) null)))))
                .thenReturn(Arrays.asList("{\"v\":[0.1]}", null));

        assertThat(evaluator.prepare("SELECT predict_embed(doc) FROM t", SESSION, backend, List.of(), "us-east-1"),
                equalTo(true));

        verify(backend).execute(argThat(sql -> sql.startsWith("INSERT INTO pg_temp._floci_udf_cache")
                && sql.contains("E'{\"v\":[0.1]}'") && sql.contains(", NULL)")));
        verify(backend).execute(LambdaUdfEvaluator.SET_EXECUTE_MODE_SQL);
        verifyNoInteractions(invoker);
    }

    @Test
    void dispatchesCallsOfOneRoundToTheInvokerOfEachFunction() {
        models.bind(CHURN);
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(SUM.bindingName(), "[\"1\",\"2\"]"),
                        List.of(CHURN.functionSignatureKey(), "[\"1\",\"2\"]")))
                .thenReturn(List.of());
        List<List<String>> row = List.of(List.of("1", "2"));
        when(invoker.invoke(eq(SUM), any(), anyString(), anyString(), anyLong(), eq(row))).thenReturn(List.of("3"));
        when(mlInvoker.invoke(eq(CHURN), any(), anyString(), eq(row))).thenReturn(List.of("1"));

        evaluator.prepare("SELECT exfunc_sum(1, 2), predict_churn(1, 2)", SESSION, backend, List.of(), "us-east-1");

        verify(invoker, times(1)).invoke(any(), any(), anyString(), anyString(), anyLong(), anyList());
        verify(mlInvoker, times(1)).invoke(any(), any(), anyString(), anyList());
    }

    @Test
    void assumesRolesForTheUserRunningTheStatementNotTheOneThatLoggedIn() {
        models.bind(CHURN);
        SpectrumSession loggedIn = SESSION.withDatabaseUser("bob");
        SpectrumSession running = loggedIn.withDatabaseUser("alice");
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(SUM.bindingName(), "[\"1\",\"2\"]"),
                        List.of(CHURN.functionSignatureKey(), "[\"1\",\"2\"]")))
                .thenReturn(List.of());
        List<List<String>> row = List.of(List.of("1", "2"));
        when(invoker.invoke(eq(SUM), eq(running), anyString(), eq("alice"), anyLong(), eq(row)))
                .thenReturn(List.of("3"));
        when(mlInvoker.invoke(eq(CHURN), eq(running), anyString(), eq(row))).thenReturn(List.of("1"));

        evaluator.prepare("SELECT exfunc_sum(1, 2), predict_churn(1, 2)", loggedIn, backend, List.of(), "us-east-1");

        verify(invoker).invoke(eq(SUM), eq(running), anyString(), eq("alice"), anyLong(), eq(row));
        verify(mlInvoker).invoke(eq(CHURN), eq(running), anyString(), eq(row));
        assertThat(running.roleCaller().databaseUser(), equalTo("alice"));
    }

    @Test
    void keepsTheSessionsUserWhereTheBackendNamesNone() {
        SpectrumSession loggedIn = SESSION.withDatabaseUser("bob");
        when(backend.queryString(LambdaUdfEvaluator.CURRENT_USER_SQL)).thenReturn(Optional.empty());
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(SUM.bindingName(), "[\"1\",\"2\"]")))
                .thenReturn(List.of());
        List<List<String>> row = List.of(List.of("1", "2"));
        when(invoker.invoke(eq(SUM), any(), anyString(), anyString(), anyLong(), eq(row))).thenReturn(List.of("3"));

        evaluator.prepare("SELECT exfunc_sum(1, 2)", loggedIn, backend, List.of(), "us-east-1");

        verify(invoker).invoke(eq(SUM), eq(loggedIn), anyString(), eq("admin"), anyLong(), eq(row));
    }

    @Test
    void feedsALambdaResultToANestedPredictionFunction() {
        models.bind(CHURN);
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(SUM.bindingName(), "[\"2\",\"3\"]")))
                .thenReturn(List.of(List.of(CHURN.functionSignatureKey(), "[\"5\",\"1\"]")))
                .thenReturn(List.of());
        when(invoker.invoke(eq(SUM), any(), anyString(), anyString(), anyLong(), eq(List.of(List.of("2", "3")))))
                .thenReturn(List.of("5"));
        when(mlInvoker.invoke(eq(CHURN), any(), anyString(), eq(List.of(List.of("5", "1")))))
                .thenReturn(List.of("0"));

        evaluator.prepare("SELECT predict_churn(exfunc_sum(2, 3), 1)", SESSION, backend, List.of(), "us-east-1");

        InOrder order = inOrder(invoker, mlInvoker);
        order.verify(invoker).invoke(eq(SUM), any(), anyString(), anyString(), anyLong(), anyList());
        order.verify(mlInvoker).invoke(eq(CHURN), any(), anyString(), anyList());
        verify(backend).execute(LambdaUdfEvaluator.SET_EXECUTE_MODE_SQL);
    }

    @Test
    void neverEnablesExecuteModeWhenTheEndpointFails() {
        models.bind(CHURN);
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(CHURN.functionSignatureKey(), "[\"1\",\"2\"]")));
        when(mlInvoker.invoke(eq(CHURN), any(), anyString(), anyList()))
                .thenThrow(new SpectrumSqlException("XX000", "ModelError"));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("SELECT predict_churn(1, 2)", SESSION, backend, List.of(), "us-east-1"));

        assertThat(error.sqlState(), equalTo("XX000"));
        verify(backend).execute("ROLLBACK");
        verify(backend, never()).execute(LambdaUdfEvaluator.SET_EXECUTE_MODE_SQL);
    }

    @Test
    void refusesACollectedCallWhoseBindingIsGone() {
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(CHURN.functionSignatureKey(), "[\"1\",\"2\"]")));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("SELECT exfunc_sum(1, 2)", SESSION, backend, List.of(), "us-east-1"));

        assertThat(error.sqlState(), equalTo("42883"));
        verifyNoInteractions(invoker, mlInvoker);
    }

    @Test
    void detectsExternalFunctionCallsRespectingSchemaQualificationAndArity() {
        assertThat(evaluator.referencesExternalFunction("SELECT exfunc_sum(1, 2)", SESSION), equalTo(true));
        assertThat(evaluator.referencesExternalFunction("SELECT public.EXFUNC_SUM(a, b) FROM t", SESSION), equalTo(true));
        assertThat(evaluator.referencesExternalFunction("SELECT exfunc_sum(coalesce(a, 0), b) FROM t", SESSION),
                equalTo(true));
        assertThat(evaluator.referencesExternalFunction("SELECT other.exfunc_sum(1, 2)", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT exfunc_sum(1)", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT exfunc_sum(1, 2, 3)", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT 'exfunc_sum(1, 2)'", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT 1 -- exfunc_sum(1, 2)", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT exfunc_sum FROM t", SESSION), equalTo(false));
        assertThat(evaluator.referencesExternalFunction("SELECT other_fn(1, 2)", SESSION), equalTo(false));
    }

    @Test
    void skipsPreparationWhenParametersAreNullOrNoFunctionIsReferenced() {
        assertThat(evaluator.prepare("SELECT exfunc_sum($1, $2)", SESSION, backend, null, "us-east-1"), equalTo(false));
        assertThat(evaluator.prepare("SELECT 1", SESSION, backend, List.of(), "us-east-1"), equalTo(false));

        verifyNoInteractions(backend, invoker);
    }

    @Test
    void rejectsMultiStatementAndTransactionControlSql() {
        SpectrumSqlException multi = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("BEGIN; INSERT INTO t SELECT exfunc_sum(1, 2); COMMIT;",
                        SESSION, backend, List.of(), "us-east-1"));
        assertThat(multi.sqlState(), equalTo("0A000"));

        SpectrumSqlException callBlock = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("CALL exfunc_sum(1, 2)",
                        SESSION, backend, List.of(), "us-east-1"));
        assertThat(callBlock.sqlState(), equalTo("0A000"));

        // Dollar-quoted DO bodies are not detected as direct UDF calls, so execute mode is never enabled for them.
        assertThat(evaluator.prepare("DO $$ BEGIN PERFORM exfunc_sum(1, 2); END $$",
                SESSION, backend, List.of(), "us-east-1"), equalTo(false));

        verifyNoInteractions(backend, invoker);
    }

    @Test
    void rejectsVolatileArgumentExpressions() {
        SpectrumSqlException seq = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("SELECT exfunc_sum(nextval('s'), 1)",
                        SESSION, backend, List.of(), "us-east-1"));
        assertThat(seq.sqlState(), equalTo("0A000"));
        assertThat(seq.getMessage(), containsString("nextval()"));

        SpectrumSqlException rand = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("SELECT exfunc_sum((random() * 10)::int, 1)",
                        SESSION, backend, List.of(), "us-east-1"));
        assertThat(rand.sqlState(), equalTo("0A000"));
        assertThat(rand.getMessage(), containsString("random()"));

        SpectrumSqlException statementTime = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("SELECT exfunc_sum(extract(second FROM statement_timestamp())::int, 1)",
                        SESSION, backend, List.of(), "us-east-1"));
        assertThat(statementTime.sqlState(), equalTo("0A000"));
        assertThat(statementTime.getMessage(), containsString("statement_timestamp()"));

        verifyNoInteractions(backend, invoker);
    }

    @Test
    void collectsInvokesCachesWithReadOnlyGuardAndEnablesExecuteModeInAutoCommit() {
        String key = SUM.bindingName();
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(key, "[\"1\",\"2\"]"), List.of(key, "[null,\"5\"]")))
                .thenReturn(List.of());
        when(invoker.invoke(eq(SUM), eq(RUNNING), eq("us-east-1"), eq("alice"), anyLong(),
                eq(List.of(List.of("1", "2"), Arrays.asList(null, "5")))))
                .thenReturn(Arrays.asList("3", null));

        assertThat(evaluator.prepare("SELECT exfunc_sum(a, b) FROM t", SESSION, backend, List.of(), "us-east-1"),
                equalTo(true));

        InOrder order = inOrder(backend);
        order.verify(backend).execute(LambdaUdfEvaluator.CREATE_PENDING_TABLE_SQL);
        order.verify(backend).execute(LambdaUdfEvaluator.CREATE_CACHE_TABLE_SQL);
        order.verify(backend).execute(LambdaUdfEvaluator.CREATE_CACHE_GUARD_FN_SQL);
        order.verify(backend).execute(LambdaUdfEvaluator.CREATE_CACHE_GUARD_TRIGGER_SQL);
        order.verify(backend).execute(LambdaUdfEvaluator.DISABLE_CACHE_GUARD_SQL);
        order.verify(backend).execute(LambdaUdfEvaluator.TRUNCATE_CACHE_SQL);
        order.verify(backend).execute(LambdaUdfEvaluator.ENABLE_CACHE_GUARD_SQL);
        order.verify(backend).execute("BEGIN");
        order.verify(backend).execute(LambdaUdfEvaluator.SET_COLLECT_MODE_SQL);
        order.verify(backend).execute("SELECT exfunc_sum(a, b) FROM t", List.of());
        order.verify(backend).queryRows(LambdaUdfEvaluator.READ_PENDING_SQL);
        order.verify(backend).execute("ROLLBACK");
        order.verify(backend).execute(LambdaUdfEvaluator.DISABLE_CACHE_GUARD_SQL);
        order.verify(backend).execute(argThat(sql -> sql.startsWith("INSERT INTO pg_temp._floci_udf_cache")
                && sql.contains("E'3'") && sql.contains(", NULL)")));
        order.verify(backend).execute(LambdaUdfEvaluator.ENABLE_CACHE_GUARD_SQL);
        order.verify(backend).execute("BEGIN");
        order.verify(backend).execute(LambdaUdfEvaluator.SET_COLLECT_MODE_SQL);
        order.verify(backend).execute("SELECT exfunc_sum(a, b) FROM t", List.of());
        order.verify(backend).queryRows(LambdaUdfEvaluator.READ_PENDING_SQL);
        order.verify(backend).execute("ROLLBACK");
        order.verify(backend).execute(LambdaUdfEvaluator.SET_EXECUTE_MODE_SQL);
    }

    @Test
    void runsMultipleCollectRoundsForNestedCalls() {
        functions.replace(DOUBLE);
        String sumKey = SUM.bindingName();
        String doubleKey = DOUBLE.bindingName();
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(sumKey, "[\"2\",\"3\"]")))
                .thenReturn(List.of(List.of(doubleKey, "[\"5\"]")))
                .thenReturn(List.of());
        when(invoker.invoke(eq(SUM), eq(RUNNING), eq("us-east-1"), eq("alice"), anyLong(),
                eq(List.of(List.of("2", "3")))))
                .thenReturn(List.of("5"));
        when(invoker.invoke(eq(DOUBLE), eq(RUNNING), eq("us-east-1"), eq("alice"), anyLong(),
                eq(List.of(List.of("5")))))
                .thenReturn(List.of("10"));

        evaluator.prepare("SELECT exfunc_double(exfunc_sum(2, 3))", SESSION, backend, List.of(), "us-east-1");

        verify(invoker, times(1)).invoke(eq(SUM), any(), anyString(), anyString(), anyLong(), anyList());
        verify(invoker, times(1)).invoke(eq(DOUBLE), any(), anyString(), anyString(), anyLong(), anyList());
        verify(backend).execute(LambdaUdfEvaluator.SET_EXECUTE_MODE_SQL);
    }

    @Test
    void usesSavepointInsideExplicitTransaction() {
        SpectrumSession inTx = new SpectrumSession(ACCOUNT, CLUSTER, "dev", List.of(), true);
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL)).thenReturn(List.of());

        evaluator.prepare("SELECT exfunc_sum(1, 2)", inTx, backend, List.of(), "us-east-1");

        InOrder txOrder = inOrder(backend);
        txOrder.verify(backend).execute("SAVEPOINT _floci_udf_collect");
        txOrder.verify(backend).execute("ROLLBACK TO SAVEPOINT _floci_udf_collect");
        txOrder.verify(backend).execute("RELEASE SAVEPOINT _floci_udf_collect");
        verify(backend, never()).execute("BEGIN");
        verify(backend, never()).execute("ROLLBACK");
    }

    @Test
    void usesSubtransactionCollectorAndRawBinaryParametersForExtendedQuery() {
        BackendSql extended = mock(BackendSql.class);
        when(extended.usesSubtransactionCollect()).thenReturn(true);
        when(extended.queryString(LambdaUdfEvaluator.CURRENT_USER_SQL)).thenReturn(Optional.of("alice"));
        when(extended.resolveParameterTypeOids(eq("SELECT exfunc_sum($1, $2)"), anyList(), eq(2)))
                .thenReturn(List.of(23, 23));
        String key = SUM.bindingName();
        String pendingJson = "[[\"" + key + "\",\"[\\\"10\\\",\\\"20\\\"]\"]]";
        when(extended.queryString(argThat(sql -> sql != null && sql.startsWith("SELECT pg_temp._floci_udf_collect_")),
                any(BackendSql.RawParameters.class)))
                .thenReturn(Optional.of(pendingJson))
                .thenReturn(Optional.of("[]"));
        when(invoker.invoke(eq(SUM), eq(RUNNING), eq("us-east-1"), eq("alice"), anyLong(),
                eq(List.of(List.of("10", "20")))))
                .thenReturn(List.of("30"));

        byte[] rawBind = new byte[]{0, 1, 0, 1, 0, 2, 0, 0, 0, 4, 0, 0, 0, 10, 0, 0, 0, 4, 0, 0, 0, 20};
        BackendSql.RawParameters raw = new BackendSql.RawParameters(List.of(23, 23), 2, rawBind);

        evaluator.prepare("SELECT exfunc_sum($1, $2)", SESSION, extended, List.of("10", "20"), raw, "us-east-1");

        verify(extended, never()).execute("SAVEPOINT _floci_udf_collect");
        verify(extended, never()).execute("BEGIN");
        verify(extended).resolveParameterTypeOids("SELECT exfunc_sum($1, $2)", List.of(23, 23), 2);
        verify(extended).execute(argThat(sql -> sql.contains("CREATE FUNCTION pg_temp._floci_udf_collect_")
                && sql.contains("pg_catalog.format_type(23, -1)")
                && sql.contains("USING p1, p2")));
        verify(extended, times(2)).queryString(
                argThat(sql -> sql != null && sql.startsWith("SELECT pg_temp._floci_udf_collect_")),
                argThat(params -> params != null && params.count() == 2
                        && Arrays.equals(params.bindSection(), rawBind)));
        verify(extended).execute(argThat(sql -> sql.contains("DROP FUNCTION IF EXISTS pg_temp._floci_udf_collect_")));
        verify(extended).execute(LambdaUdfEvaluator.SET_EXECUTE_MODE_SQL);
    }

    @Test
    void resetStateClearsModeAndCache() {
        evaluator.resetState(backend);

        InOrder order = inOrder(backend);
        order.verify(backend).execute(LambdaUdfEvaluator.RESET_MODE_SQL);
        order.verify(backend).execute(LambdaUdfEvaluator.RESET_CACHE_SQL);
    }

    @Test
    void rollsBackCollectTransactionWhenCollectQueryFails() {
        doThrow(new SpectrumReadException("42P01", "relation \"missing\" does not exist"))
                .when(backend).execute("SELECT exfunc_sum(a, b) FROM missing", List.of());

        SpectrumReadException error = assertThrows(SpectrumReadException.class,
                () -> evaluator.prepare("SELECT exfunc_sum(a, b) FROM missing", SESSION, backend, List.of(), "us-east-1"));

        assertThat(error.sqlState(), equalTo("42P01"));
        verify(backend).execute("BEGIN");
        verify(backend).execute("ROLLBACK");
        verify(backend, never()).execute(LambdaUdfEvaluator.SET_EXECUTE_MODE_SQL);
    }

    @Test
    void stopsAfterMaximumNestingRounds() {
        String key = SUM.bindingName();
        when(backend.queryRows(LambdaUdfEvaluator.READ_PENDING_SQL))
                .thenReturn(List.of(List.of(key, "[\"1\",\"2\"]")));
        when(invoker.invoke(eq(SUM), any(), anyString(), anyString(), anyLong(), anyList()))
                .thenReturn(List.of("3"));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> evaluator.prepare("SELECT exfunc_sum(1, 2)", SESSION, backend, List.of(), "us-east-1"));

        assertThat(error.sqlState(), equalTo("54001"));
        assertThat(error.getMessage(), containsString(String.valueOf(LambdaUdfEvaluator.MAX_ROUNDS)));
    }
}

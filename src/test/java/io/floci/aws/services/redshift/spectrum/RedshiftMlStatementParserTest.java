package io.floci.aws.services.redshift.spectrum;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftMlStatementParserTest {

    private final ExternalStatementParser parser = new ExternalStatementParser();

    @Test
    void parsesScalarCreateModelWithDefaultRole() {
        ExternalStatement parsed = parser.parse("""
                CREATE MODEL analytics.churn_model
                FUNCTION predict_churn (varchar, int, float4, float8)
                RETURNS int
                SAGEMAKER 'churn-endpoint'
                IAM_ROLE default;
                """).orElseThrow();

        ExternalStatement.CreateModel model = (ExternalStatement.CreateModel) parsed;
        assertEquals("analytics", model.schemaName());
        assertEquals("churn_model", model.modelName());
        assertEquals("predict_churn", model.functionName());
        assertEquals(List.of("character varying", "integer", "real", "double precision"), model.argumentTypes());
        assertEquals("integer", model.returnType());
        assertEquals("churn-endpoint", model.endpointName());
        assertNull(model.endpointModelName());
        assertTrue(model.defaultIamRole());
        assertNull(model.iamRoleArn());
        assertEquals(Integer.MAX_VALUE, model.maxBatchRows());
        assertFalse(model.maxBatchRowsSpecified());
    }

    @Test
    void parsesSuperCreateModelWithSettingsAndExplicitRole() {
        ExternalStatement parsed = parser.parse("""
                CREATE MODEL llm_model
                FUNCTION invoke_llm (prompt super)
                RETURNS SUPER
                SAGEMAKER 'llm-endpoint'
                IAM_ROLE 'arn:aws:iam::000000000000:role/ml-role'
                SETTINGS (MAX_BATCH_ROWS 1)
                """).orElseThrow();

        ExternalStatement.CreateModel model = (ExternalStatement.CreateModel) parsed;
        assertNull(model.schemaName());
        assertEquals("llm_model", model.modelName());
        assertEquals(List.of("pg_catalog.super"), model.argumentTypes());
        assertEquals("pg_catalog.super", model.returnType());
        assertFalse(model.defaultIamRole());
        assertEquals("arn:aws:iam::000000000000:role/ml-role", model.iamRoleArn());
        assertEquals(1, model.maxBatchRows());
        assertTrue(model.maxBatchRowsSpecified());
    }

    @Test
    void parsesMultiModelSageMakerEndpointAndRejectsInvalidModelNames() {
        for (String clause : List.of(
                "SAGEMAKER 'multi-ep' : 'model.tar.gz'",
                "SAGEMAKER 'multi-ep':'model.tar.gz'",
                "SAGEMAKER 'multi-ep' :'model.tar.gz'",
                "SAGEMAKER 'multi-ep': 'model.tar.gz'")) {
            ExternalStatement.CreateModel model = (ExternalStatement.CreateModel) parser.parse(
                    "CREATE MODEL m FUNCTION f(int) RETURNS int " + clause + " IAM_ROLE default").orElseThrow();
            assertEquals("multi-ep", model.endpointName());
            assertEquals("model.tar.gz", model.endpointModelName());
        }

        for (String badClause : List.of(
                "SAGEMAKER 'multi-ep' :",
                "SAGEMAKER 'multi-ep' : ''",
                "SAGEMAKER 'multi-ep' : unquoted")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                    "CREATE MODEL m FUNCTION f(int) RETURNS int " + badClause + " IAM_ROLE default"));
            assertEquals("42601", error.sqlState());
        }
    }

    @Test
    void rejectsMultipleArgumentsOrNonSuperReturnForSuperInput() {
        for (String sql : List.of(
                "CREATE MODEL m FUNCTION f(super, super) RETURNS super SAGEMAKER 'ep' IAM_ROLE default"
                        + " SETTINGS (MAX_BATCH_ROWS 1)",
                "CREATE MODEL m FUNCTION f(super, int) RETURNS super SAGEMAKER 'ep' IAM_ROLE default"
                        + " SETTINGS (MAX_BATCH_ROWS 1)",
                "CREATE MODEL m FUNCTION f(super) RETURNS int SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(super) RETURNS int SAGEMAKER 'ep' IAM_ROLE default"
                        + " SETTINGS (MAX_BATCH_ROWS 1)")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(sql));
            assertEquals("42601", error.sqlState(), "Expected 42601 for: " + sql);
        }
    }

    @Test
    void requiresMaxBatchRowsForSuperInputAndOutput() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse("""
                CREATE MODEL bad_super
                FUNCTION bad_fn (super)
                RETURNS super
                SAGEMAKER 'ep'
                IAM_ROLE default
                """));
        assertEquals("42601", error.sqlState());
        assertTrue(error.getMessage().contains("MAX_BATCH_ROWS"));
    }

    @Test
    void rejectsOutOfRangeMaxBatchRows() {
        for (String rows : List.of("0", "2147483648")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse("""
                    CREATE MODEL bad_batch
                    FUNCTION bad_fn (int)
                    RETURNS int
                    SAGEMAKER 'ep'
                    IAM_ROLE default
                    SETTINGS (MAX_BATCH_ROWS %s)
                    """.formatted(rows)));
            assertEquals("22023", error.sqlState(), rows);
        }
    }

    @Test
    void rejectsMissingRepeatedAndUnknownClauses() {
        for (String sql : List.of(
                "CREATE MODEL m SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int SAGEMAKER 'ep'",
                "CREATE MODEL m FUNCTION f(int) RETURNS int SAGEMAKER 'ep' SAGEMAKER 'ep2' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default"
                        + " SETTINGS (MAX_BATCH_ROWS 1, MAX_BATCH_ROWS 2)",
                "CREATE MODEL m FUNCTION f(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default LIMIT 5")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(sql), sql);
            assertEquals("42601", error.sqlState(), sql);
        }

        SpectrumSqlException setting = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE MODEL m FUNCTION f(int) RETURNS int SAGEMAKER 'ep' IAM_ROLE default SETTINGS (MAX_CELLS 5)"));
        assertEquals("0A000", setting.sqlState());
    }

    @Test
    void rejectsAutoMlAndLocalInferenceClauses() {
        for (String sql : List.of(
                "CREATE MODEL m FROM (SELECT 1) TARGET y SAGEMAKER 'bucket' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int AUTO ON SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int MODEL_TYPE XGBOOST SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int PROBLEM_TYPE REGRESSION SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int OBJECTIVE 'MSE' SAGEMAKER 'ep' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int S3_BUCKET 's3://b' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int PREPROCESSORS '[]' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int HYPERPARAMETERS '{}' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int KMS_KEY_ID 'k' IAM_ROLE default",
                "CREATE MODEL m FUNCTION f(int) RETURNS int TARGET y IAM_ROLE default")) {
            SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(sql));
            assertEquals("0A000", error.sqlState());
            assertTrue(error.getMessage().contains("BYOM remote inference"),
                    "Expected BYOM message for: " + sql + ", got: " + error.getMessage());
        }
    }

    @Test
    void parsesReturnTypesWithModifiersAndRejectsUnbalancedParens() {
        ExternalStatement.CreateModel varcharModel = (ExternalStatement.CreateModel) parser.parse("""
                CREATE MODEL m_varchar
                FUNCTION predict_str (int)
                RETURNS VARCHAR(256)
                SAGEMAKER 'ep'
                IAM_ROLE default
                """).orElseThrow();
        assertEquals("character varying(256)", varcharModel.returnType());

        ExternalStatement.CreateModel decimalModel = (ExternalStatement.CreateModel) parser.parse("""
                CREATE MODEL m_decimal
                FUNCTION predict_num (int)
                RETURNS DECIMAL(10, 2)
                SAGEMAKER 'ep'
                IAM_ROLE default
                """).orElseThrow();
        assertEquals("numeric(10,2)", decimalModel.returnType());

        SpectrumSqlException unbalanced = assertThrows(SpectrumSqlException.class, () -> parser.parse("""
                CREATE MODEL m_bad
                FUNCTION predict_bad (int)
                RETURNS VARCHAR(256
                SAGEMAKER 'ep'
                IAM_ROLE default
                """));
        assertEquals("42601", unbalanced.sqlState());
    }

    @Test
    void acceptsQualifiedSuperInDropFunctionAndRejectsInLambdaUdf() {
        ExternalStatement.DropFunction drop = (ExternalStatement.DropFunction) parser
                .parse("DROP FUNCTION public.predict(pg_catalog.super)").orElseThrow();
        assertEquals("public", drop.schemaName());
        assertEquals("predict", drop.functionName());
        assertEquals(List.of("pg_catalog.super"), drop.argumentTypes());

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE EXTERNAL FUNCTION f(pg_catalog.super) RETURNS int STABLE LAMBDA 'f'"
                        + " IAM_ROLE 'arn:aws:iam::000000000000:role/r'"));
        assertEquals("0A000", error.sqlState());
    }

    @Test
    void parsesDropModelAndShowModel() {
        ExternalStatement.DropModel drop = (ExternalStatement.DropModel) parser
                .parse("DROP MODEL IF EXISTS analytics.churn_model;").orElseThrow();
        assertEquals("analytics", drop.schemaName());
        assertEquals("churn_model", drop.modelName());
        assertTrue(drop.ifExists());

        ExternalStatement.ShowModel showAll = (ExternalStatement.ShowModel) parser
                .parse("SHOW MODEL ALL;").orElseThrow();
        assertTrue(showAll.all());

        ExternalStatement.ShowModel showOne = (ExternalStatement.ShowModel) parser
                .parse("SHOW MODEL analytics.churn_model").orElseThrow();
        assertFalse(showOne.all());
        assertEquals("analytics", showOne.schemaName());
        assertEquals("churn_model", showOne.modelName());
    }

    @Test
    void allowsReservedWordsInParamOrEndpointNamesAndCompactSettings() {
        ExternalStatement.CreateModel model = (ExternalStatement.CreateModel) parser.parse("""
                CREATE MODEL m
                FUNCTION predict (target int)
                RETURNS int
                SAGEMAKER 'auto on endpoint'
                IAM_ROLE default
                SETTINGS(MAX_BATCH_ROWS 5,)
                """).orElseThrow();
        assertEquals("auto on endpoint", model.endpointName());
        assertEquals(5, model.maxBatchRows());
        assertTrue(model.maxBatchRowsSpecified());
    }

    @Test
    void keepsSuperRejectedForLambdaUdfs() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> parser.parse(
                "CREATE EXTERNAL FUNCTION f(int) RETURNS SUPER STABLE LAMBDA 'f'"
                        + " IAM_ROLE 'arn:aws:iam::000000000000:role/r'"));
        assertEquals("0A000", error.sqlState());
    }
}

package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RedshiftHashTableSqlRewriterTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            CREATE TABLE #STAGING (id int)|CREATE TEMP TABLE "#staging" (id int)
            CREATE TEMP TABLE #Staging (id int)|CREATE TEMP TABLE "#staging" (id int)
            CREATE TEMPORARY TABLE #Staging (id int)|CREATE TEMPORARY TABLE "#staging" (id int)
            CREATE TABLE IF NOT EXISTS #Staging (id int)|CREATE TEMP TABLE IF NOT EXISTS "#staging" (id int)
            CREATE TABLE #Staging AS SELECT 1 AS id|CREATE TEMP TABLE "#staging" AS SELECT 1 AS id
            SELECT 1 AS id INTO #Staging|SELECT 1 AS id INTO TEMP "#staging"
            SELECT 1 AS id INTO TABLE #Staging|SELECT 1 AS id INTO TEMP TABLE "#staging"
            SELECT 1 AS id INTO TEMP TABLE #Staging|SELECT 1 AS id INTO TEMP TABLE "#staging"
            SELECT 1 AS id INTO TEMPORARY TABLE #Staging|SELECT 1 AS id INTO TEMPORARY TABLE "#staging"
            CREATE TABLE #Stage AS SELECT * FROM #Source|CREATE TEMP TABLE "#stage" AS SELECT * FROM "#source"
            SELECT * INTO #Stage FROM #Source|SELECT * INTO TEMP "#stage" FROM "#source"
            SELECT id FROM #Staging|SELECT id FROM "#staging"
            SELECT s.id FROM #Staging s JOIN #OTHER o ON s.id = o.id|SELECT s.id FROM "#staging" s JOIN "#other" o ON s.id = o.id
            INSERT INTO #Staging VALUES (1)|INSERT INTO "#staging" VALUES (1)
            UPDATE #Staging SET id = 2|UPDATE "#staging" SET id = 2
            DELETE FROM #Staging|DELETE FROM "#staging"
            DROP TABLE IF EXISTS #Staging|DROP TABLE IF EXISTS "#staging"
            COPY #Staging (id) FROM STDIN|COPY "#staging" (id) FROM STDIN
            COPY #Staging FROM 's3://b/#key'|COPY "#staging" FROM 's3://b/#key'
            MERGE INTO final_table USING #Stage s ON final_table.id = s.id WHEN MATCHED THEN UPDATE SET id = s.id|MERGE INTO final_table USING "#stage" s ON final_table.id = s.id WHEN MATCHED THEN UPDATE SET id = s.id
            """)
    void rewritesSimpleTablePositions(String source, String expected) {
        assertEquals(expected, RedshiftSqlInterceptor.rewrite(source));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT 1 # 2",
        "SELECT 'FROM #staging'",
        "SELECT 1 /* nested /* FROM #staging */ comment */",
        "SELECT \"#staging\" FROM t",
        "CREATE TABLE t (v int DEFAULT 1 # 2)",
        "SELECT 1 # 2 INTO ordinary_table",
        "SELECT 1 # 2 INTO TEMP ordinary_table",
        "SELECT * FROM public.#staging",
        "SELECT * FROM # staging",
        "SELECT $$FROM #staging$$",
        "SELECT 1; SELECT * FROM #staging",
        "SELECT extract(year FROM current_date) FROM t",
        "COPY public.#staging FROM STDIN",
        "COPY t FROM 's3://b/#key'",
        "MERGE INTO final_table USING stage s ON final_table.id = s.id WHEN MATCHED THEN UPDATE SET id = 1 # 2"
    })
    void leavesOtherSyntaxUntouched(String sql) {
        assertEquals(sql, RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void preservesComments() {
        assertEquals("CREATE /* reason */ TEMP TABLE /* table */ \"#stage\" (id int)",
                RedshiftSqlInterceptor.rewrite("CREATE /* reason */ TABLE /* table */ #Stage (id int)"));
        assertEquals("SELECT * FROM /* lookup */ \"#stage\"",
                RedshiftSqlInterceptor.rewrite("SELECT * FROM /* lookup */ #Stage"));
    }
}

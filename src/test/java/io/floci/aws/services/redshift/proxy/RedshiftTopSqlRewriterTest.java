package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RedshiftTopSqlRewriterTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "SELECT TOP 5 a FROM t | SELECT a FROM t LIMIT 5",
            "select top 5 * from t; | select * from t LIMIT 5;",
            "SELECT TOP 5* FROM t | SELECT * FROM t LIMIT 5",
            "SELECT TOP 2 a FROM t WHERE a > 1 ORDER BY a DESC | SELECT a FROM t WHERE a > 1 ORDER BY a DESC LIMIT 2",
            "SELECT TOP 2 DISTINCT a FROM t | SELECT DISTINCT a FROM t LIMIT 2",
            "SELECT TOP 2 ALL a FROM t | SELECT ALL a FROM t LIMIT 2",
            "SELECT TOP 2 a FROM t OFFSET 1 | SELECT a FROM t OFFSET 1 LIMIT 2",
            "SELECT TOP 1 a INTO x FROM t | SELECT a INTO x FROM t LIMIT 1",
            "SELECT TOP 1 a::timestamp with time zone FROM t | SELECT a::timestamp with time zone FROM t LIMIT 1",
            "SELECT TOP 1 a; SELECT TOP 2 b; SELECT c | SELECT a LIMIT 1; SELECT b LIMIT 2; SELECT c",
    })
    void movesTopToTheEndOfTheQuery(String sql, String expected) {
        assertEquals(expected, RedshiftTopSqlRewriter.rewrite(sql));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "SELECT * FROM (SELECT TOP 2 a FROM t ORDER BY a) s ORDER BY a DESC"
                    + " | SELECT * FROM (SELECT a FROM t ORDER BY a LIMIT 2) s ORDER BY a DESC",
            "SELECT TOP 1 a FROM (SELECT TOP 2 a FROM t ORDER BY a) s ORDER BY a DESC"
                    + " | SELECT a FROM (SELECT a FROM t ORDER BY a LIMIT 2) s ORDER BY a DESC LIMIT 1",
            "SELECT TOP 3 (SELECT TOP 1 b FROM u) FROM t | SELECT (SELECT b FROM u LIMIT 1) FROM t LIMIT 3",
            "WITH c AS (SELECT TOP 2 a FROM t) SELECT TOP 1 a FROM c"
                    + " | WITH c AS (SELECT a FROM t LIMIT 2) SELECT a FROM c LIMIT 1",
            "CREATE TABLE x AS SELECT TOP 2 a FROM t | CREATE TABLE x AS SELECT a FROM t LIMIT 2",
            "CREATE TABLE x AS SELECT TOP 2 a FROM t WITH NO DATA | CREATE TABLE x AS SELECT a FROM t LIMIT 2 WITH NO DATA",
            "INSERT INTO x SELECT TOP 2 a FROM t ORDER BY a | INSERT INTO x SELECT a FROM t ORDER BY a LIMIT 2",
            "DECLARE c CURSOR FOR SELECT TOP 2 a FROM t | DECLARE c CURSOR FOR SELECT a FROM t LIMIT 2",
    })
    void limitsOnlyTheQueryBlockThatHasTop(String sql, String expected) {
        assertEquals(expected, RedshiftTopSqlRewriter.rewrite(sql));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "SELECT TOP 2 a FROM t UNION SELECT b FROM u | (SELECT a FROM t LIMIT 2) UNION SELECT b FROM u",
            "SELECT a FROM t UNION ALL SELECT TOP 2 b FROM u | SELECT a FROM t UNION ALL (SELECT b FROM u LIMIT 2)",
            "SELECT a FROM t EXCEPT SELECT TOP 2 b FROM u ORDER BY 1"
                    + " | SELECT a FROM t EXCEPT (SELECT b FROM u LIMIT 2) ORDER BY 1",
            "SELECT TOP 1 a FROM t INTERSECT SELECT TOP 2 b FROM u LIMIT 3"
                    + " | (SELECT a FROM t LIMIT 1) INTERSECT (SELECT b FROM u LIMIT 2) LIMIT 3",
            "(SELECT TOP 2 a FROM t ORDER BY a) UNION SELECT b FROM u"
                    + " | (SELECT a FROM t ORDER BY a LIMIT 2) UNION SELECT b FROM u",
            "SELECT TOP 2 a AS union FROM t | SELECT a AS union FROM t LIMIT 2",
    })
    void limitsOneBranchOfASetOperation(String sql, String expected) {
        assertEquals(expected, RedshiftTopSqlRewriter.rewrite(sql));
    }

    @Test
    void putsTheLimitBeforeATrailingComment() {
        assertEquals("SELECT /* n */ a FROM t LIMIT 5 -- done\n",
                RedshiftTopSqlRewriter.rewrite("SELECT TOP 5 /* n */ a FROM t -- done\n"));
    }

    @Test
    void rewritesRoutineBodies() {
        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t ORDER BY a LIMIT 2 LOOP
                    INSERT INTO x SELECT r.a LIMIT 1;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT TOP 2 a FROM t ORDER BY a LOOP
                    INSERT INTO x SELECT TOP 1 r.a;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));
    }

    @Test
    void keepsLimitNextToTopSoPostgresRejectsIt() {
        assertEquals("SELECT a FROM t LIMIT 3 LIMIT 2",
                RedshiftTopSqlRewriter.rewrite("SELECT TOP 2 a FROM t LIMIT 3"));
    }

    @Test
    void allowsColumnNamedLoopInRoutineBodies() {
        assertEquals("""
                CREATE PROCEDURE p() AS $$
                BEGIN
                  INSERT INTO dst SELECT loop FROM t LIMIT 1;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                BEGIN
                  INSERT INTO dst SELECT TOP 1 loop FROM t;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT loop FROM t ORDER BY loop LIMIT 1 LOOP
                    INSERT INTO dst VALUES (r.loop);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT TOP 1 loop FROM t ORDER BY loop LOOP
                    INSERT INTO dst VALUES (r.loop);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a, loop FROM t LIMIT 2 LOOP
                    INSERT INTO dst VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT TOP 2 a, loop FROM t LOOP
                    INSERT INTO dst VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN WITH c AS (SELECT a FROM t) SELECT a FROM c LIMIT 2 LOOP
                    INSERT INTO x VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN WITH c AS (SELECT a FROM t) SELECT TOP 2 a FROM c LOOP
                    INSERT INTO x VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t UNION ALL (SELECT a FROM u LIMIT 2) LOOP
                    INSERT INTO x VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t UNION ALL SELECT TOP 2 a FROM u LOOP
                    INSERT INTO x VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t LOOP
                    INSERT INTO dst SELECT loop FROM u LIMIT 1;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t LOOP
                    INSERT INTO dst SELECT TOP 1 loop FROM u;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t LIMIT 2 LOOP
                    <<inner>>
                    FOR i IN 1..3 LOOP
                      INSERT INTO x VALUES (r.a + i);
                    END LOOP;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT TOP 2 a FROM t LOOP
                    <<inner>>
                    FOR i IN 1..3 LOOP
                      INSERT INTO x VALUES (r.a + i);
                    END LOOP;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t LIMIT 2 LOOP
                    FETCH c INTO x;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT TOP 2 a FROM t LOOP
                    FETCH c INTO x;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t LIMIT 2 LOOP
                    FETCH NEXT FROM c INTO x;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT TOP 2 a FROM t LOOP
                    FETCH NEXT FROM c INTO x;
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));

        assertEquals("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT a FROM t WHERE loop < 5 LIMIT 1 LOOP
                    INSERT INTO x VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql""", RedshiftTopSqlRewriter.rewrite("""
                CREATE PROCEDURE p() AS $$
                DECLARE r RECORD;
                BEGIN
                  FOR r IN SELECT TOP 1 a FROM t WHERE loop < 5 LOOP
                    INSERT INTO x VALUES (r.a);
                  END LOOP;
                END;
                $$ LANGUAGE plpgsql"""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT top FROM t",
            "SELECT top, 5 FROM t",
            "SELECT \"top\" 5 FROM t",
            "SELECT 'SELECT TOP 5 a'",
            "SELECT $$SELECT TOP 5 a$$",
            "SELECT 1 -- SELECT TOP 5 a",
            "SELECT TOP 2.5 a FROM t",
            "SELECT TOP -1 a FROM t",
            "SELECT TOP $1 a FROM t",
            "SELECT TOP (5) a FROM t",
            "SELECT DISTINCT TOP 5 a FROM t",
            "SELECT TOP 5 FROM t",
            "SELECT TOP 5",
            "SELECT TOP 5 a FROM t SELECT b FROM u",
    })
    void leavesOtherTextUnchanged(String sql) {
        assertEquals(sql, RedshiftTopSqlRewriter.rewrite(sql));
    }
}

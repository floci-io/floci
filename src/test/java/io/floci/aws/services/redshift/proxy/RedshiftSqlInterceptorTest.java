package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftSqlInterceptorTest {

    @Test
    void shouldReturnNullAndEmptyAsIs() {
        assertNull(RedshiftSqlInterceptor.rewrite(null));
        assertEquals("", RedshiftSqlInterceptor.rewrite(""));
    }

    @Test
    void shouldReturnSameInstanceWhenNoMatchOccursFastPath() {
        String sql = "SELECT * FROM my_table WHERE id = 1";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertSame(sql, rewritten, "Fast-path must return the identical string reference");
    }

    @Test
    void defaultSourceReadsBecomePgGetExpr() {
        String connectorQuery = "select a.attname from pg_class c, pg_attribute a, pg_attrdef d where c.oid = "
                + "(select oid from pg_class where relname='orders_out' and relnamespace=(select oid from "
                + "pg_namespace where nspname='public')) and c.oid = a.attrelid and c.relkind = 'r' and "
                + "a.attrelid = d.adrelid and a.attnum = d.adnum and d.adsrc like '%identity%' order by 1;";

        assertEquals(connectorQuery.replace("d.adsrc", "pg_catalog.pg_get_expr(d.adbin, d.adrelid)"),
                RedshiftSqlInterceptor.rewrite(connectorQuery));
        assertEquals("SELECT pg_catalog.pg_get_expr(adbin, adrelid) AS adsrc FROM pg_attrdef",
                RedshiftSqlInterceptor.rewrite("SELECT adsrc FROM pg_attrdef"));
    }

    @Test
    void aReplacedSelectListColumnKeepsItsName() {
        assertEquals("SELECT d.adnum, pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS adsrc FROM pg_attrdef d",
                RedshiftSqlInterceptor.rewrite("SELECT d.adnum, d.adsrc FROM pg_attrdef d"));
        assertEquals("SELECT DISTINCT pg_catalog.pg_get_expr(adbin, adrelid) AS adsrc, adnum FROM pg_attrdef",
                RedshiftSqlInterceptor.rewrite("SELECT DISTINCT adsrc, adnum FROM pg_attrdef"));
        assertEquals("SELECT * FROM (SELECT pg_catalog.pg_get_expr(adbin, adrelid) AS adsrc FROM pg_attrdef) s",
                RedshiftSqlInterceptor.rewrite("SELECT * FROM (SELECT adsrc FROM pg_attrdef) s"));
    }

    @Test
    void aReplacedColumnOutsideTheSelectListGetsNoAlias() {
        assertEquals("SELECT pg_catalog.pg_get_expr(adbin, adrelid) AS def FROM pg_attrdef",
                RedshiftSqlInterceptor.rewrite("SELECT adsrc AS def FROM pg_attrdef"));
        assertEquals("SELECT upper(pg_catalog.pg_get_expr(adbin, adrelid)) FROM pg_attrdef",
                RedshiftSqlInterceptor.rewrite("SELECT upper(adsrc) FROM pg_attrdef"));
        assertEquals("SELECT coalesce(NULL, pg_catalog.pg_get_expr(adbin, adrelid)) FROM pg_attrdef",
                RedshiftSqlInterceptor.rewrite("SELECT coalesce(NULL, adsrc) FROM pg_attrdef"));
        assertEquals("SELECT adnum FROM pg_attrdef ORDER BY adnum, pg_catalog.pg_get_expr(adbin, adrelid)",
                RedshiftSqlInterceptor.rewrite("SELECT adnum FROM pg_attrdef ORDER BY adnum, adsrc"));
        assertEquals("SELECT adnum FROM pg_attrdef GROUP BY adnum, pg_catalog.pg_get_expr(adbin, adrelid)",
                RedshiftSqlInterceptor.rewrite("SELECT adnum FROM pg_attrdef GROUP BY adnum, adsrc"));
    }

    @Test
    void anAliasNamedAdsrcIsLeftAlone() {
        String jdbcColumnMetadata = "SELECT a.attname, pg_catalog.pg_get_expr(def.adbin, def.adrelid) AS adsrc "
                + "FROM pg_catalog.pg_attribute a LEFT JOIN pg_catalog.pg_attrdef def "
                + "ON (a.attrelid=def.adrelid AND a.attnum = def.adnum)";
        assertSame(jdbcColumnMetadata, RedshiftSqlInterceptor.rewrite(jdbcColumnMetadata));

        String bareAlias = "SELECT pg_get_expr(adbin, adrelid) adsrc FROM pg_attrdef";
        assertSame(bareAlias, RedshiftSqlInterceptor.rewrite(bareAlias));

        String constantAlias = "SELECT 1 AS adsrc FROM pg_catalog.pg_attrdef";
        assertSame(constantAlias, RedshiftSqlInterceptor.rewrite(constantAlias));
    }

    @Test
    void anAdsrcReadThroughAQuotedOrCommentedAliasIsReplaced() {
        assertEquals("SELECT pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS adsrc FROM pg_attrdef AS \"d\"",
                RedshiftSqlInterceptor.rewrite("SELECT d.adsrc FROM pg_attrdef AS \"d\""));
        assertEquals("SELECT pg_catalog.pg_get_expr(\"Def\".adbin, \"Def\".adrelid) AS adsrc FROM pg_attrdef \"Def\"",
                RedshiftSqlInterceptor.rewrite("SELECT \"Def\".adsrc FROM pg_attrdef \"Def\""));
        assertEquals("SELECT pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS adsrc "
                        + "FROM pg_catalog.pg_attrdef /* defaults */ AS -- alias\n d",
                RedshiftSqlInterceptor.rewrite(
                        "SELECT d.adsrc FROM pg_catalog.pg_attrdef /* defaults */ AS -- alias\n d"));
        assertEquals("SELECT /* c */ pg_catalog.pg_get_expr(d.adbin, d.adrelid) AS adsrc /* c */ FROM pg_attrdef d",
                RedshiftSqlInterceptor.rewrite("SELECT /* c */ d.adsrc /* c */ FROM pg_attrdef d"));
    }

    @Test
    void aClauseKeywordAfterPgAttrdefIsNotItsAlias() {
        assertEquals("SELECT pg_catalog.pg_get_expr(pg_attrdef.adbin, pg_attrdef.adrelid) AS adsrc FROM pg_attrdef "
                        + "MINUS SELECT 'x'",
                RedshiftSqlInterceptor.rewrite("SELECT pg_attrdef.adsrc FROM pg_attrdef MINUS SELECT 'x'"));
        assertEquals("SELECT __floci_q_1.__floci_qcol_1_1 AS adsrc FROM "
                        + "(SELECT pg_catalog.pg_get_expr(pg_attrdef.adbin, pg_attrdef.adrelid) AS __floci_qcol_1_1, "
                        + "(true) AS __floci_qpred_1 FROM pg_attrdef) AS __floci_q_1 "
                        + "WHERE __floci_q_1.__floci_qpred_1",
                RedshiftSqlInterceptor.rewrite("SELECT pg_attrdef.adsrc FROM pg_attrdef QUALIFY true"));
    }

    @Test
    void aStringLiteralEndingTheStatementSurvivesTheRewrite() {
        assertEquals("SELECT adnum FROM pg_attrdef WHERE pg_catalog.pg_get_expr(adbin, adrelid) LIKE '%identity%'",
                RedshiftSqlInterceptor.rewrite("SELECT adnum FROM pg_attrdef WHERE adsrc LIKE '%identity%'"));
    }

    @Test
    void aQuotedAliasKeepsItsCase() {
        String sql = "SELECT d.adsrc FROM pg_attrdef \"D\"";
        assertSame(sql, RedshiftSqlInterceptor.rewrite(sql));

        String commentedAlias = "SELECT pg_get_expr(adbin, adrelid) AS /* name */ adsrc FROM pg_attrdef";
        assertSame(commentedAlias, RedshiftSqlInterceptor.rewrite(commentedAlias));
    }

    @Test
    void anAdsrcColumnOfAnotherTableIsLeftAlone() {
        for (String sql : new String[] {
                "SELECT t.adsrc FROM my_table t JOIN pg_attrdef d ON d.adrelid = t.relid",
                "SELECT t.adsrc FROM my_table t, pg_catalog.pg_attrdef",
                "SELECT pg_attrdef.adsrc FROM pg_attrdef AS d",
                "SELECT s.t.adsrc FROM s.t, pg_attrdef"}) {
            assertSame(sql, RedshiftSqlInterceptor.rewrite(sql), sql);
        }
    }

    @Test
    void anAdsrcReadThroughAnyNameOfPgAttrdefIsReplaced() {
        assertEquals("SELECT pg_catalog.pg_get_expr(def.adbin, def.adrelid) AS adsrc "
                        + "FROM pg_catalog.pg_attrdef AS def JOIN my_table t ON t.adsrc IS NULL",
                RedshiftSqlInterceptor.rewrite(
                        "SELECT def.adsrc FROM pg_catalog.pg_attrdef AS def JOIN my_table t ON t.adsrc IS NULL"));
        assertEquals("SELECT pg_catalog.pg_get_expr(pg_attrdef.adbin, pg_attrdef.adrelid) AS adsrc "
                        + "FROM pg_attrdef WHERE adnum = 1",
                RedshiftSqlInterceptor.rewrite("SELECT pg_attrdef.adsrc FROM pg_attrdef WHERE adnum = 1"));
        assertEquals("SELECT pg_catalog.pg_get_expr(pg_catalog.pg_attrdef.adbin, pg_catalog.pg_attrdef.adrelid) "
                        + "AS adsrc FROM pg_catalog.pg_attrdef",
                RedshiftSqlInterceptor.rewrite("SELECT pg_catalog.pg_attrdef.adsrc FROM pg_catalog.pg_attrdef"));
    }

    @Test
    void adsrcIsLeftAloneOutsideDefaultSourceReads() {
        for (String sql : new String[] {
                "SELECT adsrc FROM my_table",
                "SELECT 'adsrc' FROM pg_attrdef",
                "SELECT \"adsrc\", my_adsrc, t.adsrc_x FROM pg_attrdef t"}) {
            assertSame(sql, RedshiftSqlInterceptor.rewrite(sql), sql);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALL", "EVEN", "KEY", "AUTO", "all", "even", "key", "auto"})
    void shouldRemoveDiststyle(String style) {
        String sql = "CREATE TABLE users (id INT, name VARCHAR(50)) DISTSTYLE " + style + ";";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(!rewritten.contains("DISTSTYLE") && !rewritten.contains("diststyle"),
                "Rewritten SQL should not contain DISTSTYLE: " + rewritten);
    }

    @Test
    void shouldRemoveDistkeyParenAndIdent() {
        String sql1 = "CREATE TABLE t (id INT) DISTKEY (id);";
        String rewritten1 = RedshiftSqlInterceptor.rewrite(sql1);
        assertTrue(!rewritten1.contains("DISTKEY"), "Should remove DISTKEY (col): " + rewritten1);

        String sql2 = "CREATE TABLE t (id INT) DISTKEY id;";
        String rewritten2 = RedshiftSqlInterceptor.rewrite(sql2);
        assertTrue(!rewritten2.contains("DISTKEY"), "Should remove DISTKEY col: " + rewritten2);

        String sql3 = "CREATE TABLE t (id INT) DISTKEY \"id\";";
        String rewritten3 = RedshiftSqlInterceptor.rewrite(sql3);
        assertTrue(!rewritten3.contains("DISTKEY"), "Should remove quoted DISTKEY \"col\": " + rewritten3);

        String sql4 = "CREATE TABLE t (id INT DISTKEY, name VARCHAR(50));";
        String rewritten4 = RedshiftSqlInterceptor.rewrite(sql4);
        assertTrue(!rewritten4.contains("DISTKEY"), "Should remove column-level DISTKEY: " + rewritten4);

        String sql5 = "CREATE TABLE t (id INT DISTKEY NOT NULL, name VARCHAR(50));";
        String rewritten5 = RedshiftSqlInterceptor.rewrite(sql5);
        assertTrue(!rewritten5.contains("DISTKEY"), "Should remove column-level DISTKEY followed by NOT NULL: " + rewritten5);
        assertTrue(rewritten5.contains("id INT NOT NULL"), "Should preserve 'id INT NOT NULL': " + rewritten5);

        String sql6 = "CREATE TABLE t (id INT DISTKEY PRIMARY KEY, code VARCHAR(10) DISTKEY UNIQUE);";
        String rewritten6 = RedshiftSqlInterceptor.rewrite(sql6);
        assertTrue(!rewritten6.contains("DISTKEY"), "Should remove column-level DISTKEY before PRIMARY KEY/UNIQUE: " + rewritten6);
        assertTrue(rewritten6.contains("id INT PRIMARY KEY"), "Should preserve PRIMARY KEY: " + rewritten6);
        assertTrue(rewritten6.contains("code VARCHAR(10) UNIQUE"), "Should preserve UNIQUE: " + rewritten6);
    }

    @Test
    void shouldRemoveSortkeyVariants() {
        String sql1 = "CREATE TABLE t (id INT, created_at TIMESTAMP) SORTKEY (created_at);";
        String rewritten1 = RedshiftSqlInterceptor.rewrite(sql1);
        assertTrue(!rewritten1.contains("SORTKEY"), "Should remove SORTKEY (col): " + rewritten1);

        String sql2 = "CREATE TABLE t (id INT, c1 INT, c2 INT) COMPOUND SORTKEY (c1, c2);";
        String rewritten2 = RedshiftSqlInterceptor.rewrite(sql2);
        assertTrue(!rewritten2.contains("SORTKEY") && !rewritten2.contains("COMPOUND"),
                "Should remove COMPOUND SORTKEY (c1, c2): " + rewritten2);

        String sql3 = "CREATE TABLE t (id INT, c1 INT, c2 INT) INTERLEAVED SORTKEY (c1, c2);";
        String rewritten3 = RedshiftSqlInterceptor.rewrite(sql3);
        assertTrue(!rewritten3.contains("SORTKEY") && !rewritten3.contains("INTERLEAVED"),
                "Should remove INTERLEAVED SORTKEY (c1, c2): " + rewritten3);

        String sql4 = "CREATE TABLE t (id INT) SORTKEY id;";
        String rewritten4 = RedshiftSqlInterceptor.rewrite(sql4);
        assertTrue(!rewritten4.contains("SORTKEY"), "Should remove SORTKEY col: " + rewritten4);

        String sql5 = "CREATE TABLE t (id INT SORTKEY, name VARCHAR(50));";
        String rewritten5 = RedshiftSqlInterceptor.rewrite(sql5);
        assertTrue(!rewritten5.contains("SORTKEY"), "Should remove column-level SORTKEY: " + rewritten5);

        String sql6 = "CREATE TABLE t (id INT SORTKEY NOT NULL, name VARCHAR(50));";
        String rewritten6 = RedshiftSqlInterceptor.rewrite(sql6);
        assertTrue(!rewritten6.contains("SORTKEY"), "Should remove column-level SORTKEY followed by NOT NULL: " + rewritten6);
        assertTrue(rewritten6.contains("id INT NOT NULL"), "Should preserve 'id INT NOT NULL': " + rewritten6);

        String sql7 = "CREATE TABLE t (id INT DISTKEY SORTKEY NOT NULL, name VARCHAR(50));";
        String rewritten7 = RedshiftSqlInterceptor.rewrite(sql7);
        assertTrue(!rewritten7.contains("DISTKEY") && !rewritten7.contains("SORTKEY"),
                "Should remove both DISTKEY and SORTKEY: " + rewritten7);
        assertTrue(rewritten7.contains("id INT NOT NULL"), "Should preserve 'id INT NOT NULL': " + rewritten7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"zstd", "az64", "RAW", "raw", "lzo", "delta", "mostly8", "text255", "text32k"})
    void shouldRemoveEncode(String codec) {
        String sql = "CREATE TABLE t (id INT ENCODE " + codec + ", name VARCHAR(50) ENCODE " + codec + ");";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(!rewritten.contains("ENCODE") && !rewritten.contains("encode"),
                "Should remove ENCODE " + codec + ": " + rewritten);
    }

    @Test
    void shouldCleanOrphanedAndDoubleCommas() {
        String sqlWithTrailingComma = "CREATE TABLE t (\n  id INT,\n  name VARCHAR(50),\n  DISTKEY (id)\n);";
        String rewritten1 = RedshiftSqlInterceptor.rewrite(sqlWithTrailingComma);
        assertTrue(!rewritten1.contains(",\n)") && !rewritten1.contains(", )") && !rewritten1.contains(",\n  )"),
                "Should remove comma before closing parenthesis: " + rewritten1);

        String sqlWithDoubleComma = "CREATE TABLE t (\n  id INT,\n  DISTKEY (id),\n  name VARCHAR(50)\n);";
        String rewritten2 = RedshiftSqlInterceptor.rewrite(sqlWithDoubleComma);
        assertTrue(!rewritten2.contains(",\n  ,") && !rewritten2.contains(", ,"),
                "Should clean double commas: " + rewritten2);
    }

    @Test
    void shouldBeIdempotent() {
        String complexSql = """
                CREATE TABLE sales (
                    sale_id INT ENCODE az64,
                    cust_id INT ENCODE zstd,
                    sale_date DATE ENCODE raw,
                    amount NUMERIC(10,2) ENCODE az64
                )
                DISTSTYLE KEY
                DISTKEY (cust_id)
                COMPOUND SORTKEY (sale_date, cust_id);
                """;

        String once = RedshiftSqlInterceptor.rewrite(complexSql);
        String twice = RedshiftSqlInterceptor.rewrite(once);

        assertEquals(once, twice, "Subsequent rewrite must produce identical result");
    }

    @Test
    void shouldNotTouchNonTableDdlEvenIfItMentionsKeywords() {
        // A query that merely contains the words distkey/sortkey/encode must pass through untouched.
        String select = "SELECT distkey, sortkey FROM catalog WHERE encode = 'az64' ORDER BY distkey";
        assertSame(select, RedshiftSqlInterceptor.rewrite(select));

        String insert = "INSERT INTO audit (action) VALUES ('ran UNLOAD with ENCODE zstd')";
        assertSame(insert, RedshiftSqlInterceptor.rewrite(insert));
    }

    @Test
    void shouldKeepColumnNamedLikeAKeyword() {
        // 'sortkey' / 'distkey' as real column names (followed by a type) survive;
        // only the trailing table-level clause is stripped.
        String sql = "CREATE TABLE t (id INT, sortkey VARCHAR(20), distkey INT) DISTKEY (id) SORTKEY (sortkey);";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(rewritten.contains("sortkey VARCHAR(20)"), "column 'sortkey' must survive: " + rewritten);
        assertTrue(rewritten.contains("distkey INT"), "column 'distkey' must survive: " + rewritten);
        assertTrue(!rewritten.contains("DISTKEY (") && !rewritten.contains("SORTKEY ("),
                "table-level key clauses must be gone: " + rewritten);

        String sqlWithConstraints = "CREATE TABLE t (distkey INT NOT NULL, sortkey VARCHAR(20) NOT NULL);";
        String rewrittenWithConstraints = RedshiftSqlInterceptor.rewrite(sqlWithConstraints);
        assertTrue(rewrittenWithConstraints.contains("distkey INT NOT NULL"), "column 'distkey INT NOT NULL' must survive: " + rewrittenWithConstraints);
        assertTrue(rewrittenWithConstraints.contains("sortkey VARCHAR(20) NOT NULL"), "column 'sortkey VARCHAR(20) NOT NULL' must survive: " + rewrittenWithConstraints);
    }

    @Test
    void shouldNotStripEncodeWhenFollowedByAnOrdinaryType() {
        // A column literally named 'encode' of type varchar is not a Redshift ENCODE clause.
        String sql = "CREATE TABLE t (id INT, encode VARCHAR(50));";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(rewritten.contains("encode VARCHAR(50)"), "column 'encode' must survive: " + rewritten);
    }

    @Test
    void shouldRemoveEncodeAuto() {
        String col = RedshiftSqlInterceptor.rewrite("CREATE TABLE t (a int ENCODE AUTO, b text);");
        assertTrue(!col.contains("ENCODE"), "column-level ENCODE AUTO must be stripped: " + col);
        String table = RedshiftSqlInterceptor.rewrite("CREATE TABLE t (a int) ENCODE AUTO;");
        assertTrue(!table.contains("ENCODE"), "table-level ENCODE AUTO must be stripped: " + table);
    }

    @Test
    void shouldStripDistkeyRegardlessOfColumnAttributeOrder() {
        String sql = "CREATE TABLE t (id INT DISTKEY ENCODE az64, d date);";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(!rewritten.contains("DISTKEY") && !rewritten.contains("ENCODE"),
                "both column attributes must be stripped regardless of order: " + rewritten);
        assertEquals(rewritten, RedshiftSqlInterceptor.rewrite(rewritten), "must be idempotent");
    }

    @Test
    void shouldNotMangleStringLiteralsInsideDdl() {
        String sql = "CREATE TABLE t (a text DEFAULT 'x,)' CHECK (a <> 'SORTKEY'), b int) DISTKEY (b);";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(rewritten.contains("DEFAULT 'x,)'"), "string default must be intact: " + rewritten);
        assertTrue(rewritten.contains("'SORTKEY'"), "string literal must be intact: " + rewritten);
        assertTrue(!rewritten.contains("DISTKEY (b)"), "table-level DISTKEY clause must be gone: " + rewritten);
    }

    @Test
    void shouldNotTouchSecondStatementOfAMultiStatementBatch() {
        // The batch starts with CREATE TABLE, but the INSERT's string literal must survive verbatim.
        String sql = "CREATE TABLE a (x int); INSERT INTO log VALUES ('DISTKEY (y)');";
        assertSame(sql, RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void shouldPreserveNonDdlStatementsInMultiStatementBatch() {
        // Functions or column identifiers named like Redshift keywords in later statements must not be rewritten.
        String sql = "CREATE TABLE t (x int DISTKEY); SELECT distkey(a), encode FROM s;";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertEquals("CREATE TABLE t (x int); SELECT distkey(a), encode FROM s;", rewritten);

        String sql2 = "CREATE TABLE t (x int DISTKEY); SELECT a, distkey, b FROM s;";
        String rewritten2 = RedshiftSqlInterceptor.rewrite(sql2);
        assertEquals("CREATE TABLE t (x int); SELECT a, distkey, b FROM s;", rewritten2);
    }

    @Test
    void shouldHandleSemicolonInsideStringLiteralInDdl() {
        String sql = "CREATE TABLE t (x varchar DEFAULT ';', id int DISTKEY);";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertEquals("CREATE TABLE t (x varchar DEFAULT ';', id int);", rewritten);
    }

    @Test
    void shouldPreserveDollarQuotedStringsWithDdlKeywordsAndSemicolons() {
        String sql = "CREATE TABLE t (code text DEFAULT $$a; CREATE TABLE fake (id int DISTKEY)$$);";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertEquals(sql, rewritten, "Dollar-quoted string literal containing DDL text must not be altered");

        String sqlTagged = "CREATE TABLE t (code text DEFAULT $tag$a; CREATE TABLE fake (id int DISTKEY)$tag$);";
        String rewrittenTagged = RedshiftSqlInterceptor.rewrite(sqlTagged);
        assertEquals(sqlTagged, rewrittenTagged, "Tagged dollar-quoted string must not be altered");

        String sqlCustomTag = "CREATE TABLE t (code text DEFAULT $custom_tag$a; CREATE TABLE fake (id int DISTKEY)$custom_tag$);";
        String rewrittenCustomTag = RedshiftSqlInterceptor.rewrite(sqlCustomTag);
        assertEquals(sqlCustomTag, rewrittenCustomTag, "Custom-tagged dollar-quoted string must not be altered");

        String sqlWithDistkey = "CREATE TABLE t (code text DEFAULT $$a; CREATE TABLE fake (id int DISTKEY)$$, id int DISTKEY);";
        String rewrittenWithDistkey = RedshiftSqlInterceptor.rewrite(sqlWithDistkey);
        assertEquals("CREATE TABLE t (code text DEFAULT $$a; CREATE TABLE fake (id int DISTKEY)$$, id int);", rewrittenWithDistkey);
    }

    @Test
    void shouldHandleComprehensiveComplexDdl() {
        String complexSql = """
                CREATE TABLE public.orders (
                    order_id BIGINT NOT NULL ENCODE az64,
                    customer_id INT NOT NULL ENCODE zstd,
                    order_status VARCHAR(20) ENCODE lzo,
                    order_date TIMESTAMP WITHOUT TIME ZONE NOT NULL ENCODE raw,
                    total_amount NUMERIC(12, 4) ENCODE az64,
                    PRIMARY KEY (order_id)
                )
                DISTSTYLE AUTO
                DISTKEY (customer_id)
                INTERLEAVED SORTKEY (order_date, customer_id);
                """;

        String rewritten = RedshiftSqlInterceptor.rewrite(complexSql);
        assertTrue(!rewritten.contains("ENCODE"), "Should not contain ENCODE: " + rewritten);
        assertTrue(!rewritten.contains("DISTSTYLE"), "Should not contain DISTSTYLE: " + rewritten);
        assertTrue(!rewritten.contains("DISTKEY"), "Should not contain DISTKEY: " + rewritten);
        assertTrue(!rewritten.contains("SORTKEY"), "Should not contain SORTKEY: " + rewritten);
        assertTrue(!rewritten.contains("INTERLEAVED"), "Should not contain INTERLEAVED: " + rewritten);
        assertTrue(!rewritten.contains(",\n)"), "Should not contain trailing comma before parenthesis: " + rewritten);
    }

    @ParameterizedTest
    @ValueSource(strings = {"VARBYTE(64)", "varbyte (1024)", "VARBINARY(10)", "BINARY VARYING(16)", "binary  varying (16)"})
    void shouldTurnASizedBinaryTypeIntoTheVarbyteDomain(String type) {
        String rewritten = RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id INT, payload " + type + " NOT NULL);");

        assertEquals("CREATE TABLE t (id INT, payload varbyte NOT NULL);", rewritten);
    }

    @ParameterizedTest
    @ValueSource(strings = {"VARBYTE(10)", "VARBYTE", "VARBINARY(10)", "BINARY VARYING(10)"})
    void shouldTurnABinaryTypeThatEndsTheStatementIntoTheVarbyteDomain(String type) {
        assertEquals("ALTER TABLE t ADD COLUMN x varbyte;",
                RedshiftSqlInterceptor.rewrite("ALTER TABLE t ADD COLUMN x " + type + ";"));
        assertEquals("ALTER TABLE t ADD COLUMN x varbyte",
                RedshiftSqlInterceptor.rewrite("ALTER TABLE t ADD COLUMN x " + type));
    }

    @Test
    void shouldTurnABinaryTypeAfterWideAlignmentIntoTheVarbyteDomain() {
        String padding = " ".repeat(40);

        assertEquals("CREATE TABLE t (\n    payload" + padding + "varbyte\n);",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (\n    payload" + padding + "VARBYTE(64)\n);"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ALTER TABLE events ADD COLUMN varbinary INT",
            "ALTER TABLE events ADD varbinary INT",
            "ALTER TABLE events ADD COLUMN IF NOT EXISTS varbinary INT",
            "ALTER TABLE events RENAME COLUMN payload TO varbinary",
            "ALTER TABLE events RENAME TO varbinary",
            "CREATE TABLE t AS SELECT 1 AS varbinary",
            "CREATE TABLE t AS SELECT a, b varbinary FROM s",
            "CREATE TABLE t AS (SELECT a, b varbinary FROM s)",
            "CREATE TABLE t (varbinary INT, a INT)"})
    void shouldNotRenameAColumnOrAliasThatIsCalledLikeABinaryType(String sql) {
        assertSame(sql, RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void shouldTurnTheTypeOfAColumnCalledLikeABinaryTypeAndKeepItsName() {
        assertEquals("ALTER TABLE events ADD COLUMN varbinary varbyte",
                RedshiftSqlInterceptor.rewrite("ALTER TABLE events ADD COLUMN varbinary VARBYTE(8)"));
        assertEquals("CREATE TABLE t (varbinary varbyte, a INT)",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (varbinary VARBINARY(8), a INT)"));
        assertEquals("ALTER TABLE events ADD COLUMN IF NOT EXISTS x varbyte",
                RedshiftSqlInterceptor.rewrite("ALTER TABLE events ADD COLUMN IF NOT EXISTS x VARBYTE(8)"));
    }

    @Test
    void shouldTurnABinaryTypeAfterACommentOrALongGapIntoTheVarbyteDomain() {
        assertEquals("CREATE TABLE t (payload /* note */ varbyte, id INT)",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (payload /* note */ VARBYTE(16), id INT)"));
        assertEquals("CREATE TABLE t (payload -- note\n varbyte, id INT)",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (payload -- note\n VARBYTE(16), id INT)"));
        String gap = " ".repeat(300);
        assertEquals("CREATE TABLE t (payload" + gap + "varbyte)",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (payload" + gap + "VARBYTE(16))"));
    }

    @Test
    void shouldTurnAnUnsizedBinaryAliasIntoTheVarbyteDomain() {
        assertEquals("CREATE TABLE t (a varbyte, b varbyte);",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (a VARBINARY, b BINARY VARYING);"));
    }

    @Test
    void shouldLeaveAColumnNamedLikeABinaryTypeAlone() {
        String sql = "CREATE TABLE t (id INT, varbinary INT, binary_data INT);";

        assertSame(sql, RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void shouldLeaveASuperColumnAndABinaryTypeInAStringLiteralAlone() {
        String sql = "CREATE TABLE t (doc SUPER, note VARCHAR(20) DEFAULT 'a VARBYTE(5) b');";

        assertSame(sql, RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void shouldReadABackslashQuoteInAnEscapeStringAsPartOfTheLiteral() {
        String sql = "CREATE TABLE t (a VARCHAR(20) DEFAULT E'\\'', b INT DISTKEY, c VARCHAR(20) DEFAULT ' DISTKEY ');";

        String rewritten = RedshiftSqlInterceptor.rewrite(sql);

        assertTrue(!rewritten.contains("b INT DISTKEY"), "Should remove column-level DISTKEY: " + rewritten);
        assertTrue(rewritten.contains("DEFAULT E'\\''"), "Should keep the escape string: " + rewritten);
        assertTrue(rewritten.contains("' DISTKEY '"), "Should keep DISTKEY inside the literal: " + rewritten);
    }

    @Test
    void shouldNotTouchABinaryTypeOutsideTableDdl() {
        String sql = "SELECT CAST(x AS VARBYTE(10)) FROM t";

        assertSame(sql, RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void shouldRewriteDateaddDatediffAndSysdate() {
        assertEquals(
                "SELECT dateadd('day', 1, ts), datediff('month', ts, pg_catalog.sysdate()) FROM events",
                RedshiftSqlInterceptor.rewrite(
                        "SELECT dateadd(day, 1, ts), datediff(month, ts, sysdate) FROM events"));
    }

    @Test
    void shouldRewriteTopTogetherWithOtherRedshiftSyntax() {
        assertEquals("CREATE TABLE x  AS SELECT COALESCE(a, b) FROM t ORDER BY dateadd('day', 1, ts) LIMIT 2",
                RedshiftSqlInterceptor.rewrite(
                        "CREATE TABLE x DISTSTYLE ALL AS SELECT TOP 2 NVL(a, b) FROM t ORDER BY dateadd(day, 1, ts)"));
    }

    @Test
    void shouldKeepTheDefaultSourceColumnNameAfterTop() {
        assertEquals(RedshiftSqlInterceptor.rewrite("SELECT adsrc FROM pg_attrdef LIMIT 2"),
                RedshiftSqlInterceptor.rewrite("SELECT TOP 2 adsrc FROM pg_attrdef"));
    }

    @Test
    void shouldRewriteSysdateTogetherWithRedshiftTableDdl() {
        String sql = "CREATE TABLE events (id INT ENCODE az64, created_at TIMESTAMP DEFAULT sysdate) DISTSTYLE ALL";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(!rewritten.contains("ENCODE") && !rewritten.contains("DISTSTYLE"), rewritten);
        assertTrue(rewritten.contains("DEFAULT pg_catalog.sysdate()"), rewritten);
    }

    @Test
    void shouldRewriteQualifyTogetherWithTableDdlAndDateadd() {
        String sql = "CREATE TABLE t DISTSTYLE EVEN AS SELECT id, dt FROM events "
                + "QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY dateadd(day, 1, dt) DESC) = 1";
        String rewritten = RedshiftSqlInterceptor.rewrite(sql);
        assertTrue(!rewritten.contains("DISTSTYLE"), rewritten);
        assertTrue(!rewritten.toUpperCase(Locale.ROOT).contains("QUALIFY"), rewritten);
        assertTrue(rewritten.contains("dateadd('day', 1, dt)"), rewritten);
    }

    @Test
    void shouldIgnoreSemicolonsInsideCommentsInTableDdl() {
        assertEquals("CREATE TABLE t_semi_cmt (/* id; */ id INT, b varbyte);",
                RedshiftSqlInterceptor.rewrite(
                        "CREATE TABLE t_semi_cmt (/* id; */ id INT DISTKEY, b VARBYTE(16));"));
        assertEquals("CREATE TABLE t (-- id;\n id INT, b varbyte);",
                RedshiftSqlInterceptor.rewrite(
                        "CREATE TABLE t (-- id;\n id INT DISTKEY, b VARBYTE(16));"));
        assertEquals("/* outer /* inner; */ end */ CREATE TABLE t (/* a /* b; */ c */ id INT);",
                RedshiftSqlInterceptor.rewrite(
                        "/* outer /* inner; */ end */ CREATE TABLE t (/* a /* b; */ c */ id INT DISTKEY);"));
        assertEquals("CREATE TABLE t (/* can't; fail */ id INT);",
                RedshiftSqlInterceptor.rewrite(
                        "CREATE TABLE t (/* can't; fail */ id INT DISTKEY);"));
    }

    @Test
    void shouldIgnoreSemicolonsInsideDoubleQuotedIdentifiersInTableDdl() {
        assertEquals("CREATE TABLE \"a;b\" (id INT);",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE \"a;b\" (id INT DISTKEY);"));
        assertEquals("CREATE TABLE \"it's\"\";b\" (\"c;d\" varbyte, id INT);",
                RedshiftSqlInterceptor.rewrite(
                        "CREATE TABLE \"it's\"\";b\" (\"c;d\" VARBYTE(16), id INT DISTKEY);"));
    }

    @Test
    void shouldSplitOnlyOnTopLevelSemicolonsInMultiStatementBatch() {
        String sql = "CREATE TABLE \"a;b\" (/* id; */ id INT DISTKEY, b VARBYTE(16)); SELECT distkey FROM \"a;b\";";
        assertEquals("CREATE TABLE \"a;b\" (/* id; */ id INT, b varbyte); SELECT distkey FROM \"a;b\";",
                RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void shouldRewritePgAttrdefAdsrcWhenCommentContainsSemicolon() {
        assertEquals("SELECT pg_catalog.pg_get_expr(adbin, adrelid) AS adsrc /* ; */ FROM pg_attrdef;",
                RedshiftSqlInterceptor.rewrite("SELECT adsrc /* ; */ FROM pg_attrdef;"));
        String commentOnly = "SELECT 1 /* pg_attrdef */";
        assertSame(commentOnly, RedshiftSqlInterceptor.rewrite(commentOnly));
    }

    @Test
    void shouldSplitStatementsAfterUnquotedIdentifierContainingDollarSigns() {
        String sql = "CREATE TABLE foo$bar$ (id INT DISTKEY); SELECT distkey FROM foo$bar$;";
        assertEquals("CREATE TABLE foo$bar$ (id INT); SELECT distkey FROM foo$bar$;",
                RedshiftSqlInterceptor.rewrite(sql));
    }

    @Test
    void shouldRewriteIdentitySeedAndStepInCreateTable() {
        assertEquals(
                "CREATE TABLE t_ident (id INT GENERATED ALWAYS AS IDENTITY (START WITH 1 INCREMENT BY 1), v VARCHAR(10));",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t_ident (id INT IDENTITY(1,1), v VARCHAR(10));"));
        assertEquals(
                "CREATE TABLE t (id BIGINT GENERATED ALWAYS AS IDENTITY (START WITH 100 INCREMENT BY 10) PRIMARY KEY);",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id BIGINT identity (100, 10) PRIMARY KEY);"));
        assertEquals(
                "CREATE TABLE t (id INT NOT NULL GENERATED ALWAYS AS IDENTITY (START WITH 1 INCREMENT BY 1) );",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id INT NOT NULL IDENTITY(1, 1) DISTKEY ENCODE az64);"));
        assertEquals(
                "CREATE TABLE t (id INT GENERATED ALWAYS AS IDENTITY (START WITH 1 INCREMENT BY 1));",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id INT DISTKEY IDENTITY(1, 1));"));
    }

    @Test
    void shouldAddSequenceBoundsForNonPositiveSeedOrNegativeStepIdentity() {
        assertEquals(
                "CREATE TABLE t (id BIGINT GENERATED ALWAYS AS IDENTITY (MINVALUE 0 START WITH 0 INCREMENT BY 1));",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id BIGINT IDENTITY(0, 1));"));
        assertEquals(
                "CREATE TABLE t (id INT GENERATED ALWAYS AS IDENTITY (MINVALUE -5 START WITH -5 INCREMENT BY 2));",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id INT IDENTITY(-5, 2));"));
        assertEquals(
                "CREATE TABLE t (id INT GENERATED ALWAYS AS IDENTITY (MAXVALUE 10 START WITH 10 INCREMENT BY -3));",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id INT IDENTITY(10, -3));"));
        assertEquals(
                "CREATE TABLE t (id INT GENERATED ALWAYS AS IDENTITY (START WITH -10 INCREMENT BY -2));",
                RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id INT IDENTITY(-10, -2));"));
    }

    @Test
    void shouldRewriteGeneratedByDefaultAsIdentitySeedAndStepAndStayIdempotent() {
        String rewritten = RedshiftSqlInterceptor.rewrite(
                "CREATE TABLE t (id BIGINT GENERATED BY DEFAULT AS IDENTITY(0, 1), v VARCHAR(10));");
        assertEquals(
                "CREATE TABLE t (id BIGINT GENERATED BY DEFAULT AS IDENTITY (MINVALUE 0 START WITH 0 INCREMENT BY 1), v VARCHAR(10));",
                rewritten);
        assertSame(rewritten, RedshiftSqlInterceptor.rewrite(rewritten));

        String alwaysRewritten = RedshiftSqlInterceptor.rewrite("CREATE TABLE t (id INT IDENTITY(1, 1));");
        assertSame(alwaysRewritten, RedshiftSqlInterceptor.rewrite(alwaysRewritten));
    }

    @Test
    void shouldRewriteIdentityAlongsideCommentsContainingAsSelect() {
        assertEquals(
                "CREATE TABLE t (/* AS SELECT */ id INT GENERATED ALWAYS AS IDENTITY (START WITH 1 INCREMENT BY 1), v VARCHAR(10));",
                RedshiftSqlInterceptor.rewrite(
                        "CREATE TABLE t (/* AS SELECT */ id INT IDENTITY(1, 1), v VARCHAR(10));"));
        assertEquals(
                "CREATE TABLE t (-- AS SELECT\n id INT GENERATED ALWAYS AS IDENTITY (START WITH 1 INCREMENT BY 1));",
                RedshiftSqlInterceptor.rewrite(
                        "CREATE TABLE t (-- AS SELECT\n id INT IDENTITY(1, 1));"));
    }

    @Test
    void shouldLeaveIdentityOutsideColumnAttributesUntouched() {
        for (String sql : new String[] {
                "CREATE TABLE t (identity INT, v VARCHAR(10));",
                "CREATE TABLE t (\"IDENTITY\" INT);",
                "CREATE TABLE t (id INT, note VARCHAR(30) DEFAULT 'IDENTITY(1,1)');",
                "CREATE TABLE t (/* IDENTITY(1,1) */ id INT);",
                "CREATE TABLE t (a INT CHECK (identity(1, 2) > 0));",
                "CREATE TABLE t (a INT DEFAULT identity(1, 2));",
                "CREATE TABLE t AS SELECT identity(1, 2);",
                "CREATE TABLE t AS (SELECT identity(1, 2));",
                "CREATE TABLE t AS WITH c AS (SELECT 1) SELECT identity(1, 2);",
                "SELECT identity(1, 2);",
                "CREATE TABLE t (id INT GENERATED BY DEFAULT AS IDENTITY);"
        }) {
            assertSame(sql, RedshiftSqlInterceptor.rewrite(sql), sql);
        }
    }
}

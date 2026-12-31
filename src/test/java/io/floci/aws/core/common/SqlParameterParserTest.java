package io.floci.aws.core.common;

import io.floci.aws.core.common.SqlParameterParser.Options;
import io.floci.aws.core.common.SqlParameterParser.ParsedSql;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlParameterParserTest {

    @Test
    void blankQuotedEmptiesLiteralsIdentifiersAndDollarBodiesAndDropsComments() {
        assertEquals("select '', '' from t where a = ''",
                SqlParameterParser.blankQuoted(
                        "select 'a join b', \"group by\" from t where a = $$ x $$", Options.REDSHIFT));
        assertEquals("select 1   from t",
                SqlParameterParser.blankQuoted("select 1 /* join */ from t", Options.REDSHIFT));
    }

    @Test
    void blankQuotedReadsABackslashQuoteInAnEscapeStringAsPartOfTheLiteral() {
        assertEquals("select E'' from t join u",
                SqlParameterParser.blankQuoted("select E'\\' x' from t join u", Options.REDSHIFT));
    }

    @Test
    void literalSpansCoverStringsAndDollarBodiesButNotIdentifiersOrComments() {
        String sql = "select E'\\'' , \"a'b\", $t$ x $t$ /* 'c' */ -- 'd'\n, 'e''f'";

        List<String> literals = SqlParameterParser.literalSpans(sql, Options.REDSHIFT).stream()
                .map(span -> sql.substring(span[0], span[1])).toList();

        assertEquals(List.of("'\\''", "$t$ x $t$", "'e''f'"), literals);
    }

    @Test
    void rewritesNamedPlaceholdersToPositional() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select * from t where id = :id and name = :name", Options.REDSHIFT);

        assertEquals("select * from t where id = ? and name = ?", parsed.sql());
        assertEquals(List.of("id", "name"), parsed.parameterOrder());
    }

    @Test
    void repeatsPlaceholderOncePerOccurrence() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select * from t where a = :id or b = :id", Options.REDSHIFT);

        assertEquals("select * from t where a = ? or b = ?", parsed.sql());
        assertEquals(List.of("id", "id"), parsed.parameterOrder());
    }

    @Test
    void ignoresColonsInsideStringLiteralsAndIdentifiersWhenBackticksEnabled() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select ':notparam', \":col:\", `x:y` from t where id = :id", Options.RDS_POSTGRESQL);

        assertEquals("select ':notparam', \":col:\", `x:y` from t where id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void rdsAcceptsParameterNamesThatStartWithADigit() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select :1::int as x, :2 as y, :1", Options.RDS_POSTGRESQL);

        assertEquals("select ?::int as x, ? as y, ?", parsed.sql());
        assertEquals(List.of("1", "2", "1"), parsed.parameterOrder());
    }

    @Test
    void rdsPostgresEscapesJsonbQuestionOperatorsButNotNamedParameters() {
        String sql = "select data ? :key, data ?| array[:first, :second], data ?& array[:third] "
                + "from t where id = :id and note = '?' and \"?\" = \"?\" "
                + "/* ? :ignored */ -- ? :ignored\n and marker = $tag$? :ignored$tag$";

        ParsedSql parsed = SqlParameterParser.parse(sql, Options.RDS_POSTGRESQL);

        assertEquals("select data ?? ?, data ??| array[?, ?], data ??& array[?] "
                + "from t where id = ? and note = '?' and \"?\" = \"?\" "
                + "/* ? :ignored */ -- ? :ignored\n and marker = $tag$? :ignored$tag$", parsed.sql());
        assertEquals(List.of("key", "first", "second", "third", "id"), parsed.parameterOrder());
    }

    @Test
    void rdsPostgresEscapesEveryQuestionMarkInExistingPairs() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select data ?? :key, data ??| array[:keys], data ??& array[:all] "
                        + "from t where id = :id and note = '??' /* ?? */ and marker = $tag$??$tag$",
                Options.RDS_POSTGRESQL);

        assertEquals("select data ???? ?, data ????| array[?], data ????& array[?] "
                + "from t where id = ? and note = '??' /* ?? */ and marker = $tag$??$tag$", parsed.sql());
        assertEquals(List.of("key", "keys", "all", "id"), parsed.parameterOrder());
    }

    @Test
    void rdsPostgresEscapesEveryQuestionMarkInRuns() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select ? :one, ?? :two, ??? :three, ???? :four, :id??", Options.RDS_POSTGRESQL);

        assertEquals("select ?? ?, ???? ?, ?????? ?, ???????? ?, ? ????", parsed.sql());
        assertEquals(List.of("one", "two", "three", "four", "id"), parsed.parameterOrder());
    }

    @Test
    void rdsPostgresPreservesQuestionMarksAndColonsInsideEscapeStrings() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select E'it\\'s ? :ignored' as note, data ? :key from t", Options.RDS_POSTGRESQL);

        assertEquals("select E'it\\'s ? :ignored' as note, data ?? ? from t", parsed.sql());
        assertEquals(List.of("key"), parsed.parameterOrder());
    }

    @Test
    void mysqlLeavesQuestionOperatorsUntouched() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select data ? :key, data ?| :keys, data ?& :all", Options.RDS_MYSQL);

        assertEquals("select data ? ?, data ?| ?, data ?& ?", parsed.sql());
        assertEquals(List.of("key", "keys", "all"), parsed.parameterOrder());
    }

    @Test
    void redshiftEscapesQuestionOperatorsButNotNamedParameters() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select point '(1,1)' ?- point '(2,1)', a ?# b, c ?| d, :id? "
                        + "from t where id = :id and note = '?' and \"?\" = \"?\" "
                        + "/* ? :ignored */ -- ? :ignored\n and marker = $tag$? :ignored$tag$",
                Options.REDSHIFT);

        assertEquals("select point '(1,1)' ??- point '(2,1)', a ??# b, c ??| d, ? ?? "
                + "from t where id = ? and note = '?' and \"?\" = \"?\" "
                + "/* ? :ignored */ -- ? :ignored\n and marker = $tag$? :ignored$tag$", parsed.sql());
        assertEquals(List.of("id", "id"), parsed.parameterOrder());
    }

    @Test
    void nonConformingStringsTreatABackslashAsAnEscapeInSingleQuotedStringsOnly() {
        String sql = "select 'a\\'?b :ignored', \"c\\\" ?- :id";

        ParsedSql nonConforming = SqlParameterParser.parse(sql, Options.REDSHIFT_NON_CONFORMING_STRINGS);
        assertEquals("select 'a\\'?b :ignored', \"c\\\" ??- ?", nonConforming.sql());
        assertEquals(List.of("id"), nonConforming.parameterOrder());

        ParsedSql conforming = SqlParameterParser.parse("select 'a\\' ?- :id", Options.REDSHIFT);
        assertEquals("select 'a\\' ??- ?", conforming.sql());
        assertEquals(List.of("id"), conforming.parameterOrder());
    }

    @Test
    void postgresLineCommentEndsAtACarriageReturnAndAMysqlOneOnlyAtALineFeed() {
        String sql = "select 1 -- ? :ignored\r, a ?- :id";

        ParsedSql redshift = SqlParameterParser.parse(sql, Options.REDSHIFT);
        assertEquals("select 1 -- ? :ignored\r, a ??- ?", redshift.sql());
        assertEquals(List.of("id"), redshift.parameterOrder());
        assertEquals("select 1  \r, a", SqlParameterParser.stripComments("select 1 -- x\r, a", Options.REDSHIFT));
        assertTrue(SqlParameterParser.isMultiStatement("select 1; -- x\r select 2", Options.REDSHIFT));

        ParsedSql mysql = SqlParameterParser.parse(sql, Options.RDS_MYSQL);
        assertEquals(sql, mysql.sql());
        assertEquals(List.of(), mysql.parameterOrder());
        assertFalse(SqlParameterParser.isMultiStatement("select 1; -- x\r select 2", Options.RDS_MYSQL));
    }

    @Test
    void redshiftAcceptsParameterNamesThatStartWithADigit() {
        ParsedSql parsed = SqlParameterParser.parse("select :1", Options.REDSHIFT);

        assertEquals("select ?", parsed.sql());
        assertEquals(List.of("1"), parsed.parameterOrder());
    }

    @Test
    void redshiftDoesNotTreatBackticksAsQuotedIdentifiers() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select `x:y` from t where id = :id", Options.REDSHIFT);

        assertEquals("select `x?` from t where id = ?", parsed.sql());
        assertEquals(List.of("y", "id"), parsed.parameterOrder());
    }

    @Test
    void preservesPostgresCastOperatorAndCastsParameters() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select id::text from t where created = :ts::timestamp", Options.REDSHIFT);

        assertEquals("select id::text from t where created = ?::timestamp", parsed.sql());
        assertEquals(List.of("ts"), parsed.parameterOrder());
    }

    @Test
    void ignoresColonsInsideComments() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select 1 -- :nope\n/* :also */ where id = :id", Options.REDSHIFT);

        assertEquals("select 1 -- :nope\n/* :also */ where id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void ignoresColonsInsideDollarQuotedStrings() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select $tag$ :nope $tag$ where id = :id", Options.REDSHIFT);

        assertEquals("select $tag$ :nope $tag$ where id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void treatsBackslashAsEscapeInStringLiteralWhenEnabled() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select * from t where note = 'it\\'s a :id' and id = :id", Options.RDS_MYSQL);

        assertEquals("select * from t where note = 'it\\'s a :id' and id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void treatsBackslashQuoteAsClosingQuoteWhenEscapesDisabled() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select 'a\\' as c, :id", Options.RDS_POSTGRESQL);

        assertEquals("select 'a\\' as c, ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void ignoresBackslashInsideBacktickIdentifierEvenWhenEscapesEnabled() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select `a\\` , id from t where id = :id", Options.RDS_MYSQL);

        assertEquals("select `a\\` , id from t where id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void backslashEscapedQuoteInsideAnEscapeStringDoesNotEndTheLiteral() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select E'it\\'s :value' as v where id = :id", Options.REDSHIFT);

        assertEquals("select E'it\\'s :value' as v where id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void rdsPostgresRecognizesBackslashEscapesInEscapeStrings() {
        ParsedSql parsed = SqlParameterParser.parse(
                "select E'it\\'s :value' as v where id = :id", Options.RDS_POSTGRESQL);

        assertEquals("select E'it\\'s :value' as v where id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void isMultiStatementIgnoresSemicolonsInsideCommentsLiteralsAndDollarQuotes() {
        assertFalse(SqlParameterParser.isMultiStatement("select 1 -- a; b\n", Options.REDSHIFT));
        assertFalse(SqlParameterParser.isMultiStatement("select * from t /* x; y */ where a = 1", Options.REDSHIFT));
        assertFalse(SqlParameterParser.isMultiStatement("select ';' as sep", Options.REDSHIFT));
        assertFalse(SqlParameterParser.isMultiStatement("select $tag$a;b$tag$", Options.REDSHIFT));
        assertFalse(SqlParameterParser.isMultiStatement("select 1;", Options.REDSHIFT));
        assertFalse(SqlParameterParser.isMultiStatement("select 1 ;  \n ", Options.REDSHIFT));
    }

    @Test
    void isMultiStatementDetectsARealSecondStatement() {
        assertTrue(SqlParameterParser.isMultiStatement("select 1; select 2", Options.REDSHIFT));
        assertTrue(SqlParameterParser.isMultiStatement("insert into t values (1); delete from t", Options.REDSHIFT));
    }

    @Test
    void nestedBlockCommentsFollowTheSqlDialect() {
        String sql = "select 1; /* outer /* inner */ select 2; */";
        assertFalse(SqlParameterParser.isMultiStatement(sql, Options.REDSHIFT));
        assertTrue(SqlParameterParser.isMultiStatement(sql, Options.RDS_MYSQL));
        assertTrue(SqlParameterParser.isMultiStatement(sql + " select 3", Options.REDSHIFT));

        ParsedSql parsed = SqlParameterParser.parse("select 1 /* outer /* inner */ :ignored */ + :value",
                Options.REDSHIFT);
        assertEquals(List.of("value"), parsed.parameterOrder());
    }

    @Test
    void escapeStringWithAnEscapedQuoteIsNotSeenAsMultiStatement() {
        assertFalse(SqlParameterParser.isMultiStatement("select E'a\\';b' as v", Options.REDSHIFT));
    }

    @Test
    void isMultiStatementRespectsBacktickOption() {
        assertTrue(SqlParameterParser.isMultiStatement("select `a;b`", Options.REDSHIFT));
        assertFalse(SqlParameterParser.isMultiStatement("select `a;b`", Options.RDS_MYSQL));
    }

    @Test
    void mysqlCommentsFollowTheMysqlLineCommentRules() {
        ParsedSql parsed = SqlParameterParser.parse("select 1--:value # :ignored\n", Options.RDS_MYSQL);
        assertEquals("select 1--? # :ignored\n", parsed.sql());
        assertEquals(List.of("value"), parsed.parameterOrder());
        assertTrue(SqlParameterParser.isMultiStatement("select 1--1; select 2", Options.RDS_MYSQL));
        assertFalse(SqlParameterParser.isMultiStatement("select 1--1; select 2", Options.REDSHIFT));
        assertFalse(SqlParameterParser.isMultiStatement("select 1; # ignored; select 2\n", Options.RDS_MYSQL));
    }

    @Test
    void mysqlCommentRulesAreIndependentOfQuotingAndParameterOptions() {
        Options options = new Options(false, false, true, false, true, false, false);
        assertFalse(SqlParameterParser.isMultiStatement("select 1; # ignored; select 2\n", options));
        assertTrue(SqlParameterParser.isMultiStatement("select 1--1; select 2", options));
        assertTrue(SqlParameterParser.isMultiStatement("select 1; /* outer /* inner */ select 2; */", options));

        ParsedSql hash = SqlParameterParser.parse("select :value # :ignored\n", options);
        assertEquals(List.of("value"), hash.parameterOrder());
        ParsedSql dash = SqlParameterParser.parse("select 1--:value", options);
        assertEquals(List.of("value"), dash.parameterOrder());
        ParsedSql block = SqlParameterParser.parse("select :first /* outer /* inner */ + :second", options);
        assertEquals(List.of("first", "second"), block.parameterOrder());
    }

    @Test
    void mysqlQuotingOptionsDoNotEnableMysqlComments() {
        Options options = new Options(true, true, false, true, false, false, false);
        assertTrue(SqlParameterParser.isMultiStatement("select 1; # not a comment", options));
        assertFalse(SqlParameterParser.isMultiStatement("select 1--1; select 2", options));
        assertFalse(SqlParameterParser.isMultiStatement("select 1; /* outer /* inner */ select 2; */", options));
    }

    @Test
    void numericNamesAreNotArraySliceBounds() {
        for (String sql : new String[] {
                "select arr[1:2] from t", "select arr[:2] from t", "select arr[1:] from t",
                "select arr[a:2] from t", "select arr[ :2] from t", "select a[b[1]:2] from t",
                "select a[f(x):2] from t", "select a[1:2][3:4] from t", "select arr[1 :2] from t",
                "select arr[1: 2] from t", "select f(x)[1 :2] from t", "select a[1][2 :3] from t",
                "select a[b[1] :2] from t", "select arr /* note */ [1:2] from t",
                "select arr -- note\n [1:2] from t", "select f(x) /* note */ [1 :2] from t",
                "select arr[1/* note */:2] from t", "select arr[:1] from t",
                "select set[1:2] from t", "select by[1:2] from t", "select values[1:2] from t"}) {
            SqlParameterParser.ParsedSql parsed =
                    SqlParameterParser.parse(sql, SqlParameterParser.Options.RDS_POSTGRESQL);
            assertEquals(sql, parsed.sql());
            assertTrue(parsed.parameterOrder().isEmpty(), sql);
        }
    }

    @Test
    void numericNamesStillParametersOutsideSlices() {
        SqlParameterParser.Options o = SqlParameterParser.Options.RDS_POSTGRESQL;
        SqlParameterParser.ParsedSql p =
                SqlParameterParser.parse("select :1, (:2), a+:3 from t where id = :4 and x in (:5,:6)", o);
        assertEquals("select ?, (?), a+? from t where id = ? and x in (?,?)", p.sql());
        assertEquals(List.of("1", "2", "3", "4", "5", "6"), p.parameterOrder());
        SqlParameterParser.ParsedSql q = SqlParameterParser.parse("select arr[1:2] from t where id = :1", o);
        assertEquals("select arr[1:2] from t where id = ?", q.sql());
        assertEquals(List.of("1"), q.parameterOrder());
    }

    @Test
    void numericNamesInsideArrayConstructorAreParameters() {
        SqlParameterParser.Options o = SqlParameterParser.Options.RDS_POSTGRESQL;
        SqlParameterParser.ParsedSql p = SqlParameterParser.parse("select ARRAY[:1] , array [ :2, :3 ]", o);
        assertEquals("select ARRAY[?] , array [ ?, ? ]", p.sql());
        assertEquals(List.of("1", "2", "3"), p.parameterOrder());
    }

    @Test
    void numericNamesNestedInsideSubscriptsFollowTheirOwnBracket() {
        SqlParameterParser.Options o = SqlParameterParser.Options.RDS_POSTGRESQL;
        SqlParameterParser.ParsedSql p = SqlParameterParser.parse(
                "select a[f(:1):2], b[(:3) :4], ARRAY[c[1:2], :5], d[ARRAY[:6][1]:2] from t where id = :7", o);
        assertEquals("select a[f(?):2], b[(?) :4], ARRAY[c[1:2], ?], d[ARRAY[?][1]:2] from t where id = ?",
                p.sql());
        assertEquals(List.of("1", "3", "5", "6", "7"), p.parameterOrder());
    }

    @Test
    void numericNamesAfterAnOperatorInsideASubscriptAreParameters() {
        SqlParameterParser.Options o = SqlParameterParser.Options.RDS_POSTGRESQL;
        SqlParameterParser.ParsedSql p = SqlParameterParser.parse(
                "select arr[1 + :1], b[2 * :2 : 3], c[x, :3], d[(1) - :4], e[1:2 + :5] from t", o);
        assertEquals("select arr[1 + ?], b[2 * ? : 3], c[x, ?], d[(1) - ?], e[1:2 + ?] from t", p.sql());
        assertEquals(List.of("1", "2", "3", "4", "5"), p.parameterOrder());
    }

    @Test
    void numericNamesInASubscriptAfterACommentAreSliceBoundsOrParametersByPosition() {
        SqlParameterParser.Options o = SqlParameterParser.Options.RDS_POSTGRESQL;
        SqlParameterParser.ParsedSql p = SqlParameterParser.parse(
                "select arr /* a */ [1:2], ARRAY /* b */ [:3], arr /* c */ [1 /* d */ + :4] from t", o);
        assertEquals("select arr /* a */ [1:2], ARRAY /* b */ [?], arr /* c */ [1 /* d */ + ?] from t",
                p.sql());
        assertEquals(List.of("3", "4"), p.parameterOrder());
    }

    @Test
    void splitStatementsIgnoresSemicolonsInCommentsIdentifiersAndLiterals() {
        String sql = "CREATE TABLE \"a;b\" (/* id; */ id INT, note TEXT DEFAULT 'x;y', "
                + "esc TEXT DEFAULT E'a\\';b', raw TEXT DEFAULT $$c;d$$, "
                + "tag TEXT DEFAULT $t$e;f$t$, \"q\"\";z\" TEXT) -- end;\n;"
                + " SELECT 1 -- trailing;";

        List<String> parts = SqlParameterParser.splitStatements(sql, Options.REDSHIFT);

        assertEquals(2, parts.size());
        assertEquals("CREATE TABLE \"a;b\" (/* id; */ id INT, note TEXT DEFAULT 'x;y', "
                + "esc TEXT DEFAULT E'a\\';b', raw TEXT DEFAULT $$c;d$$, "
                + "tag TEXT DEFAULT $t$e;f$t$, \"q\"\";z\" TEXT) -- end;\n", parts.get(0));
        assertEquals(" SELECT 1 -- trailing;", parts.get(1));
        assertEquals(sql, String.join(";", parts));
    }

    @Test
    void splitStatementsHandlesNestedBlockCommentsByDialect() {
        String sql = "select 1 /* outer /* inner; */ still; */ + 2; select 3";

        List<String> redshift = SqlParameterParser.splitStatements(sql, Options.REDSHIFT);
        List<String> mysql = SqlParameterParser.splitStatements(sql, Options.RDS_MYSQL);

        assertEquals(List.of("select 1 /* outer /* inner; */ still; */ + 2", " select 3"), redshift);
        assertEquals(List.of("select 1 /* outer /* inner; */ still", " */ + 2", " select 3"), mysql);
        assertEquals(sql, String.join(";", redshift));
        assertEquals(sql, String.join(";", mysql));
    }

    @Test
    void splitStatementsRespectsBackticksAndPreservesEmptySegments() {
        String backtickSql = "select `a;b`; select 2";
        assertEquals(List.of("select `a", "b`", " select 2"),
                SqlParameterParser.splitStatements(backtickSql, Options.REDSHIFT));
        assertEquals(List.of("select `a;b`", " select 2"),
                SqlParameterParser.splitStatements(backtickSql, Options.RDS_MYSQL));

        assertEquals(List.of(""), SqlParameterParser.splitStatements("", Options.REDSHIFT));
        assertEquals(List.of("select 1", ""), SqlParameterParser.splitStatements("select 1;", Options.REDSHIFT));
        assertEquals(List.of("select 1", "", "select 2", ""),
                SqlParameterParser.splitStatements("select 1;;select 2;", Options.REDSHIFT));
    }

    @Test
    void doesNotTreatDollarInsideIdentifierOrDigitTagAsDollarQuote() {
        assertEquals(List.of("SELECT foo$bar$", " SELECT 2"),
                SqlParameterParser.splitStatements("SELECT foo$bar$; SELECT 2", Options.REDSHIFT));
        assertEquals(List.of("SELECT foo$$bar$", " SELECT 2"),
                SqlParameterParser.splitStatements("SELECT foo$$bar$; SELECT 2", Options.REDSHIFT));
        assertEquals(List.of("SELECT $1$", " SELECT 2"),
                SqlParameterParser.splitStatements("SELECT $1$; SELECT 2", Options.REDSHIFT));
        assertTrue(SqlParameterParser.isMultiStatement("SELECT foo$bar$; SELECT 2", Options.REDSHIFT));

        ParsedSql parsed = SqlParameterParser.parse("SELECT foo$bar$ WHERE id = :id", Options.REDSHIFT);
        assertEquals("SELECT foo$bar$ WHERE id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void refactoredScannersPreserveDollarIdentifiersAndSliceBounds() {
        String sliceSql = "select foo$[1:2], foo$bar$[1:2], arr[foo$:2], ARRAY$[1:2] from t where id = :1";
        ParsedSql parsed = SqlParameterParser.parse(sliceSql, Options.RDS_POSTGRESQL);
        assertEquals("select foo$[1:2], foo$bar$[1:2], arr[foo$:2], ARRAY$[1:2] from t where id = ?", parsed.sql());
        assertEquals(List.of("1"), parsed.parameterOrder());

        String spanSql = "SELECT foo$bar$, 'a', $$lit$$ /* 'c' */ -- 'd'\n, \"col\"";
        List<String> spans = SqlParameterParser.literalSpans(spanSql, Options.REDSHIFT).stream()
                .map(span -> spanSql.substring(span[0], span[1])).toList();
        assertEquals(List.of("'a'", "$$lit$$"), spans);

        assertEquals("SELECT foo$bar$, '', ''  ",
                SqlParameterParser.blankQuoted("SELECT foo$bar$, 'a', $$lit$$ /* c */", Options.REDSHIFT));
        assertEquals("SELECT foo$bar$    \nFROM t",
                SqlParameterParser.stripComments("SELECT foo$bar$ /* c */ -- line\nFROM t", Options.REDSHIFT));
    }

    /** The table is the one of the Redshift guide's tutorial on nested data. */
    @Test
    void parseKeepsTheFieldsOfStructColumnTypes() {
        String table = """
                CREATE EXTERNAL TABLE spectrum.customers (
                  id     int,
                  name   struct<given:varchar(20), family:varchar(20)>,
                  phones array<varchar(20)>,
                  orders array<struct<shipdate:timestamp, price:double precision>>
                )
                STORED AS PARQUET
                LOCATION 's3://redshift-downloads/tickit/spectrum/customers/'""";
        assertEquals(new ParsedSql(table, List.of()), SqlParameterParser.parse(table, Options.REDSHIFT));

        String nested = "create external table s.t (a STRUCT < \"x>y\" : struct<b:int>, c:int >) location ";
        assertEquals(new ParsedSql(nested + "?", List.of("path")),
                SqlParameterParser.parse(nested + ":path", Options.REDSHIFT));
    }

    @Test
    void parseReadsParametersComparedWithAColumnNamedStruct() {
        assertEquals(new ParsedSql("select 1 from t where struct < ? and struct<b and c = ? and d > 1", List.of("a", "c")),
                SqlParameterParser.parse("select 1 from t where struct < :a and struct<b and c = :c and d > 1",
                        Options.REDSHIFT));
    }
}

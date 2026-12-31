package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SqlParameterParser.ParsedSql;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.testing.ParallelLocks;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.core.Parser;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RedshiftDataSqlParametersTest {

    static {
        Driver.load();
    }

    private final ObjectMapper om = JacksonConfig.jsonMapper();

    @Test
    void rewritesNamedPlaceholdersInOrderAndSkipsLiteralsAndCasts() {
        ParsedSql parsed = RedshiftDataSqlParameters.parse(
                "select * from t where a = :a and b = ':b' and c = :a and d = 1::int");
        assertEquals("select * from t where a = ? and b = ':b' and c = ? and d = 1::int", parsed.sql());
        assertEquals(List.of("a", "a"), parsed.parameterOrder());
    }

    @Test
    void numericParameterNamesDoNotRewriteArraySliceBounds() {
        ParsedSql parsed = RedshiftDataSqlParameters.parse("SELECT :1::int, arr[1:2], :1, :2 FROM t");
        assertEquals("SELECT ?::int, arr[1:2], ?, ? FROM t", parsed.sql());
        assertEquals(List.of("1", "1", "2"), parsed.parameterOrder());
    }

    @Test
    void questionMarkOperatorsReachTheEngineAsWrittenAndAreNotJdbcPlaceholders() throws Exception {
        ParsedSql unbound = RedshiftDataSqlParameters.parse("SELECT point '(1,1)' ?- point '(2,1)'");
        assertEquals(List.of(), unbound.parameterOrder());
        assertEquals("SELECT point '(1,1)' ?- point '(2,1)'", nativeSql(unbound));

        for (String operator : List.of("?-", "?#", "?|", "?-|", "?||")) {
            ParsedSql parsed = RedshiftDataSqlParameters.parse("select a " + operator + " b from t where id = :id");
            assertEquals(List.of("id"), parsed.parameterOrder(), operator);
            assertEquals("select a " + operator + " b from t where id = $1", nativeSql(parsed), operator);
        }
    }

    @Test
    void namedBindingRightBeforeAQuestionMarkOperatorStaysOneJdbcPlaceholder() throws Exception {
        ParsedSql parsed = RedshiftDataSqlParameters.parse("select :a?-:b");
        assertEquals(List.of("a", "b"), parsed.parameterOrder());
        assertEquals("select $1 ?-$2", nativeSql(parsed));
    }

    @Test
    void plainStatementInTheDefaultQueryModeUndoesTheEscapeToo() throws Exception {
        String sql = "SELECT point '(1,1)' ?- point '(2,1)'";
        ParsedSql parsed = RedshiftDataSqlParameters.parse(sql);
        // No bind parameters, statements split: how pgjdbc parses Statement.execute in the extended query mode.
        assertEquals(sql, Parser.parseJdbcSql(parsed.sql(), true, false, true, false, false).getFirst().nativeSql);
    }

    @Test
    void sessionWithoutStandardConformingStringsKeepsAQuestionMarkInsideABackslashString() throws Exception {
        String sql = "select 'a\\'?b', x ?- :id";

        ParsedSql parsed = RedshiftDataSqlParameters.parse(sql, false);
        assertEquals(List.of("id"), parsed.parameterOrder());
        assertEquals("select 'a\\'?b', x ?- $1",
                Parser.parseJdbcSql(parsed.sql(), false, true, false, false, false).getFirst().nativeSql);
    }

    @Test
    void questionMarkOperatorAfterACommentEndedByACarriageReturnIsNotAJdbcPlaceholder() throws Exception {
        ParsedSql parsed = RedshiftDataSqlParameters.parse("SELECT -- comment\r point '(1,1)' ?- point '(2,1)'");
        assertEquals(List.of(), parsed.parameterOrder());
        assertEquals("SELECT -- comment\r point '(1,1)' ?- point '(2,1)'", nativeSql(parsed));
    }

    @Test
    void aConnectionThatIsNotPgjdbcCountsAsStandardConformingStrings() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = JdbcConnections.open(url, "sa", "")) {
            assertTrue(RedshiftDataSqlParameters.standardConformingStrings(c));
        }
    }

    private static String nativeSql(ParsedSql parsed) throws SQLException {
        return Parser.parseJdbcSql(parsed.sql(), true, true, false, false, false).getFirst().nativeSql;
    }

    @Test
    void bindsValuesAsStringsAndDatabaseCoerces() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        try (Connection c = JdbcConnections.open(url, "sa", "")) {
            c.createStatement().execute("create table t (id int, name varchar(20))");
            c.createStatement().execute("insert into t values (2, 'bob')");
            ParsedSql parsed =
                    RedshiftDataSqlParameters.parse("select name from t where id = :id");
            try (PreparedStatement ps = c.prepareStatement(parsed.sql())) {
                RedshiftDataSqlParameters.bind(ps, parsed.parameterOrder(), Map.of("id", "2"));
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals("bob", rs.getString(1));
                }
            }
        }
    }

    @Test
    void missingParameterValueIsRejected() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = JdbcConnections.open(url, "sa", "")) {
            c.createStatement().execute("create table t (id int)");
            ParsedSql parsed =
                    RedshiftDataSqlParameters.parse("select * from t where id = :id");
            try (PreparedStatement ps = c.prepareStatement(parsed.sql())) {
                AwsException e = assertThrows(AwsException.class,
                        () -> RedshiftDataSqlParameters.bind(ps, parsed.parameterOrder(), Map.of()));
                assertEquals("ValidationException", e.getErrorCode());
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "zzz   | Parameters list doesn't contain all parameters. Missing parameters: [i]",
            "i,x   | Parameters list contains unused parameters. Unused parameters: [x]",
            "i,i   | Found duplicate named parameter \"i\"",
            "i,x,y | Parameters list contains unused parameters. Unused parameters: [x, y]"
    })
    void namesThatDoNotMatchTheSqlAreRefusedWithAwsMessages(String names, String message) {
        ObjectNode request = om.createObjectNode();
        ArrayNode parameters = request.putArray("Parameters");
        for (String name : names.split(",")) {
            parameters.addObject().put("name", name).put("value", "1");
        }

        AwsException e = assertThrows(AwsException.class,
                () -> RedshiftDataSqlParameters.parseParameters(request, List.of("select id from t where id = :i")));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    @Test
    void aStructColumnNeedsNoParameters() {
        String table = "CREATE EXTERNAL TABLE spectrum.customers (name struct<given:varchar(20), family:varchar(20)>) "
                + "STORED AS PARQUET LOCATION 's3://bucket/customers/'";

        assertEquals(Map.of(), RedshiftDataSqlParameters.parseParameters(om.createObjectNode(), List.of(table)));
    }

    @Test
    void isMultiStatementIgnoresSemicolonsInsideCommentsLiteralsAndDollarQuotes() {
        assertFalse(RedshiftDataSqlParameters.isMultiStatement("select 1 -- a; b\n"));
        assertFalse(RedshiftDataSqlParameters.isMultiStatement("select * from t /* x; y */ where a = 1"));
        assertFalse(RedshiftDataSqlParameters.isMultiStatement("select ';' as sep"));
        assertFalse(RedshiftDataSqlParameters.isMultiStatement("select $tag$a;b$tag$"));
        assertFalse(RedshiftDataSqlParameters.isMultiStatement("select 1;"));
        assertFalse(RedshiftDataSqlParameters.isMultiStatement("select 1 ;  \n "));
    }

    @Test
    void isMultiStatementDetectsARealSecondStatement() {
        assertTrue(RedshiftDataSqlParameters.isMultiStatement("select 1; select 2"));
        assertTrue(RedshiftDataSqlParameters.isMultiStatement("insert into t values (1); delete from t"));
    }

    @Test
    void backslashEscapedQuoteInsideAnEscapeStringDoesNotEndTheLiteral() {
        // E'it\'s :value' is one string literal; :value is literal text, not a bind marker.
        ParsedSql parsed =
                RedshiftDataSqlParameters.parse("select E'it\\'s :value' as v where id = :id");
        assertEquals("select E'it\\'s :value' as v where id = ?", parsed.sql());
        assertEquals(List.of("id"), parsed.parameterOrder());
    }

    @Test
    void escapeStringWithAnEscapedQuoteIsNotSeenAsMultiStatement() {
        assertFalse(RedshiftDataSqlParameters.isMultiStatement("select E'a\\';b' as v"));
    }

    @Test
    void plainLiteralStillTreatsBackslashLiterally() {
        // Not an E'' string: backslash is an ordinary character, '' still ends the literal.
        ParsedSql parsed =
                RedshiftDataSqlParameters.parse("select 'a\\' , :x");
        assertEquals("select 'a\\' , ?", parsed.sql());
        assertEquals(List.of("x"), parsed.parameterOrder());
    }

    @Test
    void doesNotTreatBackticksAsQuotedIdentifiers() {
        ParsedSql parsed =
                RedshiftDataSqlParameters.parse("select `x:y` from t where id = :id");
        assertEquals("select `x?` from t where id = ?", parsed.sql());
        assertEquals(List.of("y", "id"), parsed.parameterOrder());

        assertTrue(RedshiftDataSqlParameters.isMultiStatement("select `a;b`"));
    }
}

package io.floci.aws.services.redshift;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * LISTAGG, MEDIAN, RATIO_TO_REPORT and APPROXIMATE COUNT through the Redshift proxy on PostgreSQL 15, with the
 * WINSALES examples of the Redshift Database Developer Guide.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftAggregateFunctionsDockerNightlyIntegrationTest extends RedshiftSqlFunctionsTestSupport {

    private static final String WINSALES = """
            INSERT INTO winsales VALUES
            (30001, '2003-08-02', 3, 'b', 10), (10001, '2003-12-24', 1, 'c', 10), (10005, '2003-12-24', 1, 'a', 30),
            (40001, '2004-01-09', 4, 'a', 40), (10006, '2004-01-18', 1, 'c', 10), (20001, '2004-02-12', 2, 'b', 20),
            (40005, '2004-02-12', 4, 'a', 10), (20002, '2004-02-16', 2, 'c', 20), (30003, '2004-04-18', 3, 'b', 15),
            (30004, '2004-04-18', 3, 'b', 20), (30007, '2004-09-07', 3, 'c', 30)""";

    @Test
    void aggregateAndWindowFunctionsMatchTheGuide() throws Exception {
        try (Connection connection = connect("aggregates"); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE winsales (salesid int, dateid date, sellerid int, buyerid varchar(10), qty int)");
            statement.execute(WINSALES);

            assertEquals(List.of("11122333344"), column(statement,
                    "SELECT DISTINCT LISTAGG(sellerid) WITHIN GROUP (ORDER BY sellerid) OVER () AS listagg FROM winsales"));
            assertEquals(List.of("2003-08-02,2004-04-18,2004-04-18,2004-02-12"), column(statement,
                    "SELECT LISTAGG(dateid, ',') WITHIN GROUP (ORDER BY sellerid DESC, salesid ASC) FROM winsales "
                            + "WHERE buyerid = 'b'"));
            assertEquals(List.of("2003-08-02,2004-04-18,2004-02-12"), column(statement,
                    "SELECT LISTAGG(DISTINCT dateid, ',') WITHIN GROUP (ORDER BY sellerid DESC, salesid ASC) "
                            + "FROM winsales WHERE buyerid = 'b'"));
            assertEquals(List.of("10005,40001,40005", "20001,30001,30003,30004", "10001,10006,20002,30007"),
                    column(statement, "SELECT LISTAGG(salesid, ',') WITHIN GROUP (ORDER BY salesid) FROM winsales "
                            + "GROUP BY buyerid ORDER BY buyerid"));
            assertEquals(List.of("a|b"), column(statement, "SELECT LISTAGG(DISTINCT v, '|') WITHIN GROUP (ORDER BY v) "
                    + "FROM (VALUES ('b'), ('a'), ('a '), (''), (NULL)) AS t(v)"));
            assertEquals(List.of("none,10,2"), column(statement, "SELECT LISTAGG(v, ',') "
                    + "WITHIN GROUP (ORDER BY k DESC) FROM (VALUES ('2', 2), ('none', NULL), ('10', 10)) AS t(v, k)"));

            assertEquals(List.of("10.0", "20.0", "17.5", "25.0"), column(statement,
                    "SELECT MEDIAN(qty) FROM winsales GROUP BY sellerid ORDER BY sellerid"));
            assertEquals(List.of("10.0", "20.0", "17.5", "25.0"), column(statement, "SELECT DISTINCT ON (sellerid) "
                    + "MEDIAN(qty) OVER (PARTITION BY sellerid) FROM winsales ORDER BY sellerid"));
            assertEquals("2004-02-12", column(statement, "SELECT MEDIAN(dateid) FROM winsales").getFirst());

            assertEquals(List.of("0.2", "0.8"), column(statement, "SELECT RATIO_TO_REPORT(qty) "
                    + "OVER (PARTITION BY sellerid) FROM winsales WHERE sellerid = 4 ORDER BY qty"));
            assertEquals(List.of("4"), column(statement,
                    "SELECT APPROXIMATE COUNT(DISTINCT sellerid) FROM winsales"));
        }
    }

    @Test
    void listaggOrdersEverySortKeyTypeAsAPlainOrderByDoes() throws Exception {
        try (Connection connection = connect("aggkeys"); Statement statement = connection.createStatement()) {
            for (String keys : List.of(
                    "(1, 9::smallint), (2, 10), (3, NULL)", "(1, 9223372036854775806), (2, 9223372036854775807)",
                    "(1, 9.5), (2, 10.25)", "(1, 'NaN'::numeric), (2, 10)",
                    "(1, 9.5::real), (2, 10)", "(1, 'NaN'::float8), (2, 'Infinity'), (3, '-Infinity'), (4, 5)",
                    "(1, 'b'::varchar), (2, 'a')", "(1, 'b'::char(3)), (2, 'a')", "(1, true), (2, false)",
                    "(1, '10:00'::time), (2, '09:00')", "(1, '10:00+00'::timetz), (2, '10:30+02')",
                    "(1, '12000-01-01'::date), (2, '2024-01-01')", "(1, '2024-01-02'::timestamp), (2, 'infinity')",
                    "(1, '2024-01-01 00:00+00'::timestamptz), (2, '2024-01-01 01:00+02')")) {
                for (String order : List.of("k", "k DESC", "k NULLS FIRST", "k DESC NULLS LAST")) {
                    String from = " FROM (VALUES " + keys + ") AS t(id, k)";
                    String expected = String.join(",", column(statement, "SELECT id" + from + " ORDER BY " + order));
                    String call = "(id, ',') WITHIN GROUP (ORDER BY " + order + ")";
                    assertEquals(List.of(expected), column(statement, "SELECT LISTAGG" + call + from), keys + order);
                    assertEquals(List.of(expected), column(statement, "SELECT LISTAGG(DISTINCT id, ',') "
                            + "WITHIN GROUP (ORDER BY " + order + ")" + from), keys + order);
                    assertEquals(expected, column(statement, "SELECT LISTAGG" + call + " OVER ()" + from).getFirst(),
                            keys + order);
                }
            }
        }
    }

    @Test
    void ratioToReportAddsUpInDoublePrecision() throws Exception {
        try (Connection connection = connect("aggratio"); Statement statement = connection.createStatement()) {
            assertEquals(List.of("0.5", "0.5"), column(statement, "SELECT RATIO_TO_REPORT(v) OVER () "
                    + "FROM (VALUES (3e38::real), (3e38::real)) AS t(v)"));
            assertEquals(List.of("0.25", "0.75"), column(statement, "SELECT RATIO_TO_REPORT(v) OVER () "
                    + "FROM (VALUES ('1'::varchar), ('3')) AS t(v) ORDER BY v"));
            assertNull(column(statement, "SELECT RATIO_TO_REPORT(NULL) OVER ()").getFirst());
            assertEquals(List.of("0.25", "0.75"), column(statement, "SELECT RATIO_TO_REPORT(ratio_to_report_amount) "
                    + "OVER () FROM (VALUES (1), (3)) AS t(ratio_to_report_amount) ORDER BY 1"));
        }
    }

    @Test
    void ratioToReportReadsARandomValueOncePerRow() throws Exception {
        try (Connection connection = connect("aggrandom"); Statement statement = connection.createStatement()) {
            assertEquals(List.of("1.000000", "1.000000"), column(statement, "SELECT ROUND(SUM(r)::numeric, 6) FROM ("
                    + "SELECT g % 2 AS p, RATIO_TO_REPORT(RANDOM()) OVER (PARTITION BY g % 2) AS r "
                    + "FROM generate_series(1, 200) AS g) AS t GROUP BY p"));
        }
    }

    @Test
    void roundSupportsDoublePrecisionWithScaleIncludingRatioToReport() throws Exception {
        try (Connection connection = connect("agground"); Statement statement = connection.createStatement()) {
            assertEquals(List.of("0.25", "0.75", "0.33", "0.67"), column(statement,
                    "SELECT ROUND(RATIO_TO_REPORT(amount) OVER (PARTITION BY region), 2) "
                            + "FROM (VALUES ('a', 10), ('a', 30), ('b', 1), ('b', 2)) AS sales(region, amount) "
                            + "ORDER BY region, amount"));
            assertEquals(List.of("1.3", "-1.3", "1200", "NaN", "Infinity", "-Infinity"), column(statement,
                    "SELECT ROUND(v, d) FROM (VALUES "
                            + "(1, 1.25::double precision, 1), "
                            + "(2, -1.25::double precision, 1), "
                            + "(3, 1234.56::double precision, -2), "
                            + "(4, 'NaN'::double precision, 2), "
                            + "(5, 'Infinity'::double precision, 2), "
                            + "(6, '-Infinity'::double precision, 2)) AS t(ord, v, d) ORDER BY ord"));
            assertEquals(List.of("9007199254740992", "9007199254740991", "1000000000000000", "1000000000000010"),
                    column(statement,
                            "SELECT ROUND(v, d)::bigint FROM (VALUES "
                                    + "(1, 9007199254740992::double precision, 0), "
                                    + "(2, 9007199254740991::double precision, 2), "
                                    + "(3, 1000000000000004::double precision, -1), "
                                    + "(4, 1000000000000006::double precision, -1)) AS t(ord, v, d) ORDER BY ord"));
            assertEquals(List.of("123456789012345.8"), column(statement,
                    "SELECT ROUND(123456789012345.75::double precision, 1)"));
        }
    }

    @Test
    void medianOfTheLargestDoublesDoesNotOverflow() throws Exception {
        try (Connection connection = connect("aggmedian"); Statement statement = connection.createStatement()) {
            for (String[] row : new String[][] {{"-1e308", "1e308", "0.0"}, {"1e308", "1.5e308", "1.25E308"},
                    {"-1.5e308", "-1e308", "-1.25E308"}, {"-1", "2", "0.5"}, {"5", "Infinity", "Infinity"},
                    {"-Infinity", "5", "-Infinity"}, {"-Infinity", "Infinity", "NaN"}}) {
                assertEquals(Double.valueOf(row[2]), Double.valueOf(column(statement, "SELECT MEDIAN(v) FROM (VALUES ('"
                        + row[0] + "'::float8), ('" + row[1] + "')) AS t(v)").getFirst()), row[0] + ", " + row[1]);
            }
        }
    }

    @Test
    void viewsAndProceduresCanUseTheFunctions() throws Exception {
        try (Connection connection = connect("aggviews"); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE src (g int, v int)");
            statement.execute("INSERT INTO src VALUES (1, 2), (1, 1), (2, 3)");
            statement.execute("CREATE VIEW lists AS SELECT g, LISTAGG(DISTINCT v, ',') WITHIN GROUP (ORDER BY v) AS l, "
                    + "MEDIAN(v) AS m FROM src GROUP BY g");
            assertEquals(List.of("1,2/1.5", "3/3.0"), column(statement, "SELECT l || '/' || m FROM lists ORDER BY g"));
            statement.execute("CREATE TABLE out_lists (l varchar(100))");
            statement.execute("CREATE PROCEDURE fill() AS $$ BEGIN INSERT INTO out_lists "
                    + "SELECT LISTAGG(v, '-') WITHIN GROUP (ORDER BY v DESC) FROM src; END; $$ LANGUAGE plpgsql");
            statement.execute("CALL fill()");
            assertEquals(List.of("3-2-1"), column(statement, "SELECT l FROM out_lists"));
        }
    }

    @Test
    void columnsKeepTheirRedshiftNamesAndParametersBind() throws Exception {
        try (Connection connection = connect("aggnames");
             PreparedStatement query = connection.prepareStatement("SELECT LISTAGG(v, ?) WITHIN GROUP (ORDER BY v), "
                     + "MEDIAN(v), (SELECT RATIO_TO_REPORT(1) OVER ()) FROM (VALUES (1), (2)) AS t(v) WHERE v < ?")) {
            query.setString(1, "-");
            query.setInt(2, 9);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                assertEquals("1-2", rows.getString("listagg"));
                assertEquals("1.5", rows.getString("median"));
                assertEquals(1.0, rows.getDouble("ratio_to_report"));
            }
        }
    }

    @Test
    void listaggRefusesADelimiterThatDiffersBetweenRows() throws Exception {
        try (Connection connection = connect("aggdelimiter"); Statement statement = connection.createStatement()) {
            String from = " FROM (VALUES (1, ','), (2, '-'), (3, NULL)) AS t(v, d)";
            for (String call : List.of("LISTAGG(v, d)", "LISTAGG(DISTINCT v, d)", "LISTAGG(v, d) OVER ()",
                    "LISTAGG(v, d) WITHIN GROUP (ORDER BY v)")) {
                SQLException error = assertThrows(SQLException.class, () -> column(statement, "SELECT " + call + from));
                assertThat(call, error.getMessage(), containsString("LISTAGG delimiter must be a constant"));
            }
            assertEquals(List.of("1\n2\n3"), column(statement,
                    "SELECT LISTAGG(v, CHR(10)) WITHIN GROUP (ORDER BY v)" + from));
            assertEquals(List.of("3, 2, 1"), column(statement,
                    "SELECT LISTAGG(v, ',' || ' ') WITHIN GROUP (ORDER BY v DESC)" + from));
            assertEquals(List.of("123"), column(statement,
                    "SELECT LISTAGG(v, NULL) WITHIN GROUP (ORDER BY v)" + from));
            statement.execute("CREATE TABLE joined (l varchar(100))");
            statement.execute("CREATE PROCEDURE join_with(sep varchar) AS $$ BEGIN INSERT INTO joined "
                    + "SELECT LISTAGG(v, sep) WITHIN GROUP (ORDER BY v) FROM (SELECT 1 AS v UNION SELECT 2) AS t; "
                    + "END; $$ LANGUAGE plpgsql");
            statement.execute("CALL join_with('|')");
            assertEquals(List.of("1|2"), column(statement, "SELECT l FROM joined"));
        }
    }

    @Test
    void listaggFailsPastTheMaximumVarcharSize() throws Exception {
        try (Connection connection = connect("agglimit"); Statement statement = connection.createStatement()) {
            assertEquals(List.of("65535"), column(statement,
                    "SELECT LEN(LISTAGG(v)) FROM (SELECT 'x'::varchar AS v FROM generate_series(1, 65535)) AS t"));
            SQLException error = assertThrows(SQLException.class, () -> column(statement,
                    "SELECT LISTAGG(v) FROM (SELECT 'x'::varchar AS v FROM generate_series(1, 65536)) AS t"));
            assertThat(error.getMessage(), containsString("Result size exceeds LISTAGG limit"));
        }
    }

    static List<String> column(Statement statement, String query) throws SQLException {
        List<String> values = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(query)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }
}

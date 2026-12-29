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
    void listaggFailsPastTheMaximumVarcharSize() throws Exception {
        try (Connection connection = connect("agglimit"); Statement statement = connection.createStatement()) {
            assertEquals(List.of("65535"), column(statement,
                    "SELECT LEN(LISTAGG(v)) FROM (SELECT 'x'::varchar AS v FROM generate_series(1, 65535)) AS t"));
            SQLException error = assertThrows(SQLException.class, () -> column(statement,
                    "SELECT LISTAGG(v) FROM (SELECT 'x'::varchar AS v FROM generate_series(1, 65536)) AS t"));
            assertThat(error.getMessage(), containsString("Result size exceeds LISTAGG limit"));
        }
    }

    private static List<String> column(Statement statement, String query) throws SQLException {
        List<String> values = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(query)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }
}

package io.floci.aws.services.redshift;

import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RedshiftTestCluster;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PartiQL path navigation and lax casting on SUPER values through the Redshift SQL proxy. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftSuperNavigationDockerNightlyIntegrationTest {

    @Inject
    RedshiftService service;

    private RedshiftTestCluster cluster;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for Redshift integration tests");
    }

    @AfterEach
    void cleanUp() {
        if (cluster != null) {
            cluster.close();
        }
    }

    private Connection connect() throws SQLException {
        cluster = RedshiftTestCluster.create(service, "supernav");
        return cluster.connect(RedshiftTestCluster.MASTER_USER);
    }

    private static String string(Statement statement, String sql) throws SQLException {
        try (ResultSet rows = statement.executeQuery(sql)) {
            assertTrue(rows.next(), sql);
            return rows.getString(1);
        }
    }

    @Test
    void navigatesDotBracketAndInlineJsonParsePaths() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE events (id INT, doc SUPER)");
            statement.execute("INSERT INTO events VALUES (1, JSON_PARSE("
                    + "'{\"a\":[{\"b\":\"hello\"},{\"b\":\"world\"}],\"k\":\"val\",\"MixedCase\":42,\"n\":null}'))");

            assertEquals("hello", string(statement, "SELECT doc.a[0].b::varchar FROM events"));
            assertEquals("world", string(statement, "SELECT t.doc.a[1].b::varchar FROM events t"));
            assertEquals("val", string(statement, "SELECT doc['k']::varchar FROM events"));
            assertEquals("42", string(statement, "SELECT doc.\"MixedCase\"::int FROM events"));
            assertEquals("2", string(statement, "SELECT JSON_SERIALIZE(JSON_PARSE('{\"a\":[1,2]}').a[1])"));
        }
    }

    @Test
    void appliesLaxModeForMissingPathsOutOfBoundsAndJsonNull() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE events (id INT, doc SUPER)");
            statement.execute("INSERT INTO events VALUES (1, JSON_PARSE('{\"arr\":[10],\"s\":\"Good\",\"n\":null}'))");

            assertNull(string(statement, "SELECT doc.missing.nested FROM events"));
            assertNull(string(statement, "SELECT doc.s.field FROM events"));
            assertNull(string(statement, "SELECT doc.s[0] FROM events"));
            assertNull(string(statement, "SELECT doc.arr[-1] FROM events"));
            assertNull(string(statement, "SELECT doc.arr[99] FROM events"));
            assertEquals("null", string(statement, "SELECT JSON_TYPEOF(doc.n) FROM events"));
            assertNull(string(statement, "SELECT doc.n.sub FROM events"));
            assertNull(string(statement, "SELECT doc.n::varchar FROM events"));
        }
    }

    @Test
    void appliesLaxScalarCastsAndReturnsNullOnMismatch() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE events (id INT, doc SUPER)");
            statement.execute("INSERT INTO events VALUES (1, JSON_PARSE("
                    + "'{\"name\":\"alice\",\"age\":30,\"price\":12.5,\"flag\":true,\"obj\":{\"x\":1}}'))");

            assertEquals("alice", string(statement, "SELECT doc.name::varchar FROM events"));
            assertEquals("30", string(statement, "SELECT doc.age::int FROM events"));
            try (ResultSet rows = statement.executeQuery("SELECT doc.price::numeric(10,2), doc.flag::boolean FROM events")) {
                assertTrue(rows.next());
                assertEquals(new BigDecimal("12.50"), rows.getBigDecimal(1));
                assertTrue(rows.getBoolean(2));
            }
            assertNull(string(statement, "SELECT doc.name::int FROM events"));
            assertNull(string(statement, "SELECT doc.obj::varchar FROM events"));
        }
    }

    @Test
    void supportsClausesCtesDerivedTablesTempTablesAndSearchPath() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA app");
            statement.execute("SET search_path TO app, public");
            statement.execute("CREATE TABLE orders (id INT, payload SUPER)");
            statement.execute("CREATE TABLE customers (id INT, name VARCHAR(50))");
            statement.execute("INSERT INTO customers VALUES (10, 'alice'), (20, 'bob')");
            statement.execute("INSERT INTO orders VALUES "
                    + "(1, JSON_PARSE('{\"cid\":10,\"cat\":\"books\"}')), "
                    + "(2, JSON_PARSE('{\"cid\":10,\"cat\":\"books\"}')), "
                    + "(3, JSON_PARSE('{\"cid\":20,\"cat\":\"music\"}'))");

            try (ResultSet rows = statement.executeQuery(
                    "SELECT o.payload.cat::varchar AS cat, COUNT(*) AS cnt "
                            + "FROM orders o JOIN customers c ON c.id = o.payload.cid::int "
                            + "WHERE o.payload.cid::int >= 10 "
                            + "GROUP BY o.payload.cat::varchar ORDER BY cat")) {
                assertTrue(rows.next());
                assertEquals("books", rows.getString(1));
                assertEquals(2, rows.getInt(2));
                assertTrue(rows.next());
                assertEquals("music", rows.getString(1));
                assertEquals(1, rows.getInt(2));
            }

            assertEquals("books", string(statement,
                    "WITH cte AS (SELECT payload AS p FROM orders WHERE id = 1) SELECT p.cat::varchar FROM cte"));
            assertEquals("music", string(statement,
                    "SELECT sub.payload.cat::varchar FROM (SELECT payload FROM orders WHERE id = 3) sub"));

            statement.execute("CREATE TEMP TABLE tmp_events (id INT, doc SUPER)");
            statement.execute("INSERT INTO tmp_events VALUES (1, JSON_PARSE('{\"k\":\"temp\"}'))");
            assertEquals("temp", string(statement, "SELECT doc.k::varchar FROM tmp_events"));
        }
    }

    @Test
    void supportsExtendedQueryParametersAndSameTableColumnName() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE doc (id INT, doc SUPER)");
            statement.execute("INSERT INTO doc VALUES (1, JSON_PARSE('{\"a\":7,\"items\":[\"x\",\"y\"]}'))");

            try (ResultSet rows = statement.executeQuery("SELECT doc.id, doc.doc.a::int FROM doc")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertEquals(7, rows.getInt(2));
            }

            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT doc.doc.items[?]::varchar FROM doc WHERE doc.doc.a::int = ?")) {
                ps.setInt(1, 1);
                ps.setInt(2, 7);
                try (ResultSet rows = ps.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals("y", rows.getString(1));
                }
            }
        }
    }

    @Test
    void supportsKeywordFieldsOverflowCastPgTempAndDml() throws Exception {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TEMP TABLE tmp_events (id INT, status VARCHAR(20), doc SUPER)");
            statement.execute("INSERT INTO tmp_events VALUES (1, 'new', JSON_PARSE("
                    + "'{\"order\":5,\"from\":\"us\",\"big\":1e20,\"ts\":\"2026-01-02T03:04:05Z\"}'))");

            assertEquals("5", string(statement, "SELECT CAST(doc.order AS int) FROM pg_temp.tmp_events"));
            assertEquals("us", string(statement, "SELECT doc.from::varchar FROM pg_temp.tmp_events"));
            assertNull(string(statement, "SELECT doc.big::int FROM pg_temp.tmp_events"));
            assertTrue(string(statement, "SELECT doc.ts::timestamp(3) with time zone FROM pg_temp.tmp_events")
                    .startsWith("2026-01-02 03:04:05"));

            statement.execute("UPDATE tmp_events SET status = doc.from::varchar WHERE doc.order::int = 5");
            assertEquals("us", string(statement, "SELECT status FROM tmp_events WHERE id = 1"));
            statement.execute("DELETE FROM tmp_events WHERE doc.order::int = 5");
            assertEquals("0", string(statement, "SELECT COUNT(*) FROM tmp_events"));
        }
    }

    @Test
    void supportsSimpleQueryModeAndMultiStatementBatches() throws Exception {
        cluster = RedshiftTestCluster.create(service, "supernav");
        try (Connection connection = cluster.connect(RedshiftTestCluster.MASTER_USER, "simple");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE events (id INT, doc SUPER); "
                    + "INSERT INTO events VALUES (1, JSON_PARSE('{\"a\":\"hi\",\"n\":123,\"flag\":5,\"flag_dec\":5.0}')); "
                    + "SELECT doc.a::varchar FROM events");
            assertEquals("hi", string(statement, "SELECT (doc.a)::varchar FROM events"));
            assertNull(string(statement, "SELECT doc.n::numeric(2,0) FROM events"));
            assertEquals("t", string(statement, "SELECT doc.flag::boolean FROM events"));
            assertNull(string(statement, "SELECT doc.flag_dec::boolean FROM events"));
        }
    }

    private static List<String> rows(Statement statement, String sql) throws SQLException {
        List<String> result = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(sql)) {
            int columns = rows.getMetaData().getColumnCount();
            while (rows.next()) {
                StringJoiner row = new StringJoiner("|");
                for (int column = 1; column <= columns; column++) {
                    row.add(String.valueOf(rows.getString(column)));
                }
                result.add(row.toString());
            }
        }
        return result;
    }

    @Test
    void unnestsSuperArraysInFrom() throws Exception {
        cluster = RedshiftTestCluster.create(service, "supernav");
        for (String queryMode : List.of("extended", "simple")) {
            try (Connection connection = cluster.connect(RedshiftTestCluster.MASTER_USER, queryMode);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS orders");
                statement.execute("CREATE TABLE orders (id INT, items SUPER)");
                statement.execute("INSERT INTO orders VALUES "
                        + "(1, JSON_PARSE('[{\"sku\":\"a\",\"tags\":[1,2]},{\"sku\":\"b\",\"tags\":[3]}]')), "
                        + "(2, JSON_PARSE('[]')), (3, JSON_PARSE('{\"sku\":\"x\"}')), (4, JSON_PARSE('7')), "
                        + "(5, NULL), (6, JSON_PARSE('[null]'))");

                assertEquals(List.of("1|a|0", "1|b|1", "6|null|0"), rows(statement,
                        "SELECT o.id, i.sku::varchar, idx FROM orders o, o.items AS i AT idx ORDER BY o.id, idx"));
                assertEquals(List.of("a|1", "a|2", "b|3"), rows(statement,
                        "SELECT i.sku::varchar, t::int FROM orders o, o.items i, i.tags t ORDER BY 1, 2"));
                assertEquals(List.of("1|2", "2|0", "3|0", "4|0", "5|0", "6|1"), rows(statement,
                        "SELECT o.id, (SELECT COUNT(*) FROM o.items i) FROM orders o ORDER BY o.id"));
                assertEquals(List.of("2|null", "3|null", "4|null", "5|null"), rows(statement,
                        "SELECT o.id, i FROM orders o LEFT JOIN o.items i WHERE i IS NULL ORDER BY o.id"));
                assertEquals(List.of("2"), rows(statement,
                        "WITH c AS (SELECT i AS item FROM orders o, o.items i) "
                                + "SELECT COUNT(item.sku) FROM c"));
                assertEquals(List.of("[1, 2]|1", "[1, 2]|2", "[3]|3"), rows(statement,
                        "SELECT array, element FROM (SELECT JSON_PARSE('[[1,2],[3]]') AS nested) f, "
                                + "f.nested AS array, array AS element ORDER BY element::int"));
                assertEquals(List.of("1|b"), rows(statement,
                        "SELECT o.id, i.sku::varchar AS sku FROM orders o, o.items i WHERE o.id = 1 "
                                + "QUALIFY ROW_NUMBER() OVER (PARTITION BY o.id ORDER BY i.sku::varchar DESC) = 1"));

                statement.execute("CREATE VIEW order_items AS "
                        + "SELECT o.id, i AS item, idx FROM orders o, o.items i AT idx");
                assertEquals(List.of("a", "b"), rows(statement,
                        "SELECT item.sku::varchar FROM order_items WHERE id = 1 ORDER BY idx"));
                statement.execute("DROP VIEW order_items");

                try (PreparedStatement ps = connection.prepareStatement(
                        "SELECT o.id FROM orders o, o.items i WHERE i.sku::varchar = ?")) {
                    ps.setString(1, "b");
                    try (ResultSet found = ps.executeQuery()) {
                        assertTrue(found.next());
                        assertEquals(1, found.getInt(1));
                    }
                }
            }
        }
    }
}

package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.TableTransformations.TargetColumn;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import org.h2.Driver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Prepares tables on a real database connection, to see what a key does to the rows the load writes after it. */
class RedshiftTableLoaderTest {

    private static final String SCHEMA = "dw";
    private static final String TABLE = "orders";
    private static final String QUALIFIED = "\"dw\".\"orders\"";

    private RedshiftTableLoader loader;
    private RedshiftEndpointOptions options;
    private Connection connection;

    @BeforeEach
    void setUp() throws SQLException {
        loader = new RedshiftTableLoader(mock(ServiceRoleAuthorizer.class), mock(IamService.class));
        options = RedshiftEndpointOptions.from(new FakeMigrationRun(TaskSettings.defaults(), Set.of())
                .targetEndpoint());
        String url = "jdbc:h2:mem:loader_" + UUID.randomUUID() + ";MODE=PostgreSQL";
        // An earlier Quarkus test can initialize DriverManager under a different class loader.
        connection = new Driver().connect(url, new Properties());
        execute("CREATE SCHEMA IF NOT EXISTS \"dw\"");
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    void sourceKeyIsEnforcedAndRepeatedValuesAreRefused() throws SQLException {
        loader.prepareTable(connection, table(null), TaskSettings.defaults(), options);

        execute("INSERT INTO " + QUALIFIED + " VALUES (1, 'first')");
        assertThrows(SQLException.class, () -> execute("INSERT INTO " + QUALIFIED + " VALUES (1, 'again')"));
    }

    @Test
    void definedKeyIsRecordedWithoutAUniquenessCheckSoRepeatedValuesLoad() throws SQLException {
        loader.prepareTable(connection, table("orders_pk"), TaskSettings.defaults(), options);

        execute("INSERT INTO " + QUALIFIED + " VALUES (1, 'first')");
        execute("INSERT INTO " + QUALIFIED + " VALUES (1, 'again')");

        assertEquals(2, count());
        String comment = comment();
        assertTrue(comment.contains("orders_pk") && comment.contains("(id)"), comment);
    }

    @Test
    void definedKeyIsRecordedOnATableCreatedUnderAnyPrepMode() throws SQLException {
        for (String prepMode : List.of(TaskSettings.TRUNCATE_BEFORE_LOAD, TaskSettings.DO_NOTHING)) {
            execute("DROP TABLE IF EXISTS " + QUALIFIED);
            loader.prepareTable(connection, table("orders_pk"), prepMode(prepMode), options);

            assertTrue(comment().contains("orders_pk"), prepMode + ": " + comment());
        }
    }

    @Test
    void existingTableKeepsItsMetadataWhenItIsKeptOrTruncated() throws SQLException {
        for (String prepMode : List.of(TaskSettings.TRUNCATE_BEFORE_LOAD, TaskSettings.DO_NOTHING)) {
            execute("DROP TABLE IF EXISTS " + QUALIFIED);
            loader.prepareTable(connection, table("orders_pk"), prepMode(TaskSettings.DO_NOTHING), options);
            execute("INSERT INTO " + QUALIFIED + " VALUES (1, 'first')");

            loader.prepareTable(connection, table("orders_pk_2"), prepMode(prepMode), options);

            assertEquals(TaskSettings.TRUNCATE_BEFORE_LOAD.equals(prepMode) ? 0 : 1, count(), prepMode);
            assertTrue(comment().contains("orders_pk") && !comment().contains("orders_pk_2"), prepMode);
        }
    }

    @Test
    void tableWhoseNameOnlyMatchesAnExistingOneByWildcardIsStillCreated() throws SQLException {
        execute("CREATE SCHEMA IF NOT EXISTS \"dw\"");
        execute("CREATE TABLE \"dw\".\"ordersax\" (id INT)");
        TargetTable lookalike = new TargetTable(SCHEMA, "orders_x", table(null).columns(), "orders_x_pk");

        loader.prepareTable(connection, lookalike, prepMode(TaskSettings.DO_NOTHING), options);

        execute("INSERT INTO \"dw\".\"orders_x\" VALUES (1, 'first')");
    }

    private static TaskSettings prepMode(String mode) {
        return TaskSettings.parse("{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"" + mode + "\"}}");
    }

    private static TargetTable table(String definedKeyName) {
        return new TargetTable(SCHEMA, TABLE, List.of(
                new TargetColumn("id", "id", DmsDataType.of(Name.INT4), false, 1, null),
                new TargetColumn("note", "note", DmsDataType.wstring(20), true, 0, null)), definedKeyName);
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private int count() throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + QUALIFIED)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private String comment() throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT REMARKS FROM INFORMATION_SCHEMA.TABLES "
                     + "WHERE TABLE_SCHEMA = '" + SCHEMA + "' AND TABLE_NAME = '" + TABLE + "'")) {
            rows.next();
            return rows.getString(1);
        }
    }
}

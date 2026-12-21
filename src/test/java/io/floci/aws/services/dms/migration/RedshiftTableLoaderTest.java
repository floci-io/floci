package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.TableTransformations.TargetColumn;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
        loader = new RedshiftTableLoader(mock(ServiceRoleAuthorizer.class), mock(IamService.class),
                (url, properties) -> DriverManager.getConnection(url));
        options = RedshiftEndpointOptions.from(new FakeMigrationRun(TaskSettings.defaults(), Set.of())
                .targetEndpoint());
        connection = DriverManager.getConnection("jdbc:h2:mem:loader_" + UUID.randomUUID() + ";MODE=PostgreSQL");
    }

    @AfterEach
    void tearDown() throws SQLException {
        connection.close();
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
    void definedKeyIsRecordedAgainWhenAnExistingTableIsKept() throws SQLException {
        TaskSettings keep = TaskSettings.parse("{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"DO_NOTHING\"}}");
        loader.prepareTable(connection, table("orders_pk"), keep, options);
        execute("INSERT INTO " + QUALIFIED + " VALUES (1, 'first')");
        loader.prepareTable(connection, table("orders_pk_2"), keep, options);

        assertEquals(1, count());
        assertTrue(comment().contains("orders_pk_2"), comment());
    }

    @Test
    void keptTableOwnedByAnotherUserStillLoadsWhenTheKeyCannotBeRecorded() throws SQLException {
        for (String prepMode : List.of(TaskSettings.TRUNCATE_BEFORE_LOAD, TaskSettings.DO_NOTHING)) {
            List<String> executed = new ArrayList<>();
            Connection refusing = mock(Connection.class);
            Statement statement = mock(Statement.class);
            when(refusing.createStatement()).thenReturn(statement);
            when(statement.execute(anyString())).thenAnswer(invocation -> {
                String sql = invocation.getArgument(0);
                if (sql.startsWith("COMMENT ON TABLE")) {
                    throw new SQLException("must be owner of table orders", "42501");
                }
                executed.add(sql);
                return false;
            });

            loader.prepareTable(refusing, table("orders_pk"),
                    TaskSettings.parse("{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"" + prepMode + "\"}}"), options);

            assertEquals(TaskSettings.TRUNCATE_BEFORE_LOAD.equals(prepMode),
                    executed.contains("TRUNCATE TABLE " + QUALIFIED), prepMode);
        }
    }

    @Test
    void otherFailuresToRecordTheKeyAreNotHidden() throws SQLException {
        Connection broken = mock(Connection.class);
        Statement statement = mock(Statement.class);
        when(broken.createStatement()).thenReturn(statement);
        when(statement.execute(anyString())).thenAnswer(invocation -> {
            if (((String) invocation.getArgument(0)).startsWith("COMMENT ON TABLE")) {
                throw new SQLException("connection reset", "08006");
            }
            return false;
        });

        assertThrows(SQLException.class, () -> loader.prepareTable(broken, table("orders_pk"),
                TaskSettings.parse("{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"DO_NOTHING\"}}"), options));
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

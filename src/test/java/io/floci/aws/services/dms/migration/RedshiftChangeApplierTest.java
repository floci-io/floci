package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.ChangedRow;
import io.floci.aws.services.dms.migration.RedshiftChangeApplier.TableChange;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.RowStreamer;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StagedTable;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;
import io.floci.aws.services.redshift.RedshiftJdbcTargets.Backend;
import org.h2.Driver;
import org.h2.api.Trigger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Applies changes on a real database connection, so the deletes and inserts are the ones a target runs. S3 and
 * {@code COPY} are replaced by a stager that keeps the CSV it is given and a loader that inserts it.
 */
class RedshiftChangeApplierTest {

    private static final String ORDERS = "\"public\".\"orders\"";

    private Connection connection;
    private RedshiftCsvStager stager;
    private RedshiftTableLoader loader;
    private RedshiftChangeApplier applier;
    private FakeMigrationRun run;
    private RedshiftTarget target;
    private ChangeTable table;
    private List<String> tablesSeenByCopy;
    private boolean csvNullsAsEmpty;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:applier_" + UUID.randomUUID() + ";MODE=PostgreSQL";
        // An earlier Quarkus test can initialize DriverManager under a different class loader.
        connection = new Driver().connect(url, new Properties());
        execute("CREATE SCHEMA \"public\"");
        execute("CREATE TABLE " + ORDERS + " (\"id\" INT PRIMARY KEY, \"note\" VARCHAR(100))");
        execute("INSERT INTO " + ORDERS + " VALUES (1, 'one'), (2, 'two'), (3, 'three')");

        table = NetChangesTest.ordersTable();
        run = new FakeMigrationRun(TaskSettings.defaults(), Set.of());
        target = new RedshiftTarget(new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"), "dev", "admin",
                "secret");
        tablesSeenByCopy = new ArrayList<>();

        Connection shared = nonClosing(connection);
        stager = mock(RedshiftCsvStager.class);
        loader = mock(RedshiftTableLoader.class);
        when(loader.openConnection(any())).thenReturn(shared);
        ByteArrayOutputStream csv = new ByteArrayOutputStream();
        when(stager.stage(anyString(), anyString(), anyString(), anyString(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    csv.reset();
                    long rows = ((RowStreamer) invocation.getArgument(6)).stream(csv);
                    return new StagedTable(List.of("staged/part-1.csv"), rows);
                });
        doAnswer(invocation -> {
            TargetTable work = invocation.getArgument(3);
            tablesSeenByCopy.add(work.table());
            insertCsv(shared, work, csv.toString(StandardCharsets.UTF_8), csvNullsAsEmpty);
            return null;
        }).when(loader).copyFiles(any(), anyString(), anyString(), any(), anyList(), any(), any());
        applier = new RedshiftChangeApplier(stager, loader);
    }

    @AfterEach
    void tearDown() throws SQLException {
        connection.close();
    }

    private static Connection nonClosing(Connection delegate) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("close")) {
                        return null;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private TableChange change(boolean truncated, List<List<String>> rows, List<List<String>> deletedKeys) {
        List<ChangedRow> changed = rows.stream()
                .map(row -> new ChangedRow(row, Set.<Integer>of(), List.of(row.getFirst()))).toList();
        return new TableChange(table, truncated, changed, deletedKeys);
    }

    private Map<ChangeTable, Long> apply(TableChange... changes) throws Exception {
        return applier.apply(run, target, RedshiftEndpointOptions.from(run.targetEndpoint()), List.of(changes), "0/1000");
    }

    private List<String> rows() throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT \"id\", \"note\" FROM " + ORDERS + " ORDER BY 1")) {
            while (result.next()) {
                rows.add(result.getInt(1) + "=" + result.getString(2));
            }
        }
        return rows;
    }

    @Test
    void replacesRowsOfChangedKeysAddsNewOnesAndDeletesGoneOnes() throws Exception {
        apply(change(false,
                List.of(List.of("2", "second"), List.of("4", "four")),
                List.of(List.of("3"))));

        assertEquals(List.of("1=one", "2=second", "4=four"), rows());
    }

    @Test
    void anUnchangedValueIsTakenFromTheTargetRowTheUpdateReplaces() throws Exception {
        Map<ChangeTable, Long> dropped = apply(new TableChange(table, false, List.of(
                new ChangedRow(Arrays.asList("2", null), Set.of(1), List.of("2")),
                new ChangedRow(Arrays.asList("5", null), Set.of(1), List.of("3"))), List.of(List.of("3"))));

        assertEquals(List.of("1=one", "2=two", "5=three"), rows());
        assertTrue(dropped.isEmpty());
    }

    @Test
    void aRowWhoseUnchangedValuesTheTargetNoLongerHoldsIsNotWrittenAndIsCounted() throws Exception {
        Map<ChangeTable, Long> dropped = apply(new TableChange(table, false, List.of(
                new ChangedRow(Arrays.asList("7", null), Set.of(1), List.of("7")),
                new ChangedRow(List.of("8", "eight"), Set.of(), List.of("8"))), List.of()));

        assertEquals(List.of("1=one", "2=two", "3=three", "8=eight"), rows());
        assertEquals(1L, dropped.get(table));
    }

    @Test
    void aNullValueStaysNullWhereCopyLoadsAnEmptyFieldAsAnEmptyString() throws Exception {
        // H2 stands in for a COPY that, without EmptyAsNull, loads an empty field into a VARCHAR as ''.
        csvNullsAsEmpty = true;

        apply(change(false, List.of(Arrays.asList("1", null), List.of("2", "")), List.of()));

        assertEquals(List.of("1=null", "2=", "3=three"), rows());
    }

    @Test
    void theWorkTableColumnsDoNotClashWithTheTableColumns() throws Exception {
        execute("DROP TABLE " + ORDERS);
        execute("CREATE TABLE " + ORDERS + " (\"id\" INT PRIMARY KEY, \"dms_nulls\" VARCHAR(100))");
        execute("INSERT INTO " + ORDERS + " VALUES (1, 'one')");
        table = NetChangesTest.ordersTable("dms_nulls");

        apply(new TableChange(table, false, List.of(
                new ChangedRow(Arrays.asList("1", null), Set.of(), List.of("1")),
                new ChangedRow(List.of("2", "two"), Set.of(), List.of("2"))), List.of()));

        List<String> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT \"id\", \"dms_nulls\" FROM " + ORDERS + " ORDER BY 1")) {
            while (result.next()) {
                rows.add(result.getInt(1) + "=" + result.getString(2));
            }
        }
        assertEquals(List.of("1=null", "2=two"), rows);
    }

    @Test
    void theBatchRecordsWhereTheTargetsChangesEndInItsOwnTransaction() throws Exception {
        run.resumed = true;
        assertEquals(null, applier.appliedThrough(run, target));

        apply(change(false, List.of(List.of("4", "four")), List.of()));

        assertEquals("0/1000", applier.appliedThrough(run, target));
    }

    @Test
    void aFailedBatchDoesNotMoveWhereTheTargetsChangesEnd() throws Exception {
        run.resumed = true;
        applier.appliedThrough(run, target);
        TableChange bad = change(false, List.of(List.of("3", "x".repeat(101))), List.of());

        assertThrows(SQLException.class, () -> apply(bad));

        assertEquals(null, applier.appliedThrough(run, target));
    }

    @Test
    void aRunThatDoesNotResumeForgetsWhereTheTargetsChangesEnded() throws Exception {
        apply(change(false, List.of(List.of("4", "four")), List.of()));

        assertEquals(null, applier.appliedThrough(run, target));
        run.resumed = true;
        assertEquals(null, applier.appliedThrough(run, target));
    }

    @Test
    void theAppliedPositionIsKeptInTheDefaultControlSchema() throws Exception {
        run.resumed = true;

        apply(change(false, List.of(List.of("4", "four")), List.of()));

        assertEquals("0/1000", applier.appliedThrough(run, target));
        assertEquals(1, count("\"public\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE + "\""));
    }

    @Test
    void theAppliedPositionIsKeptInTheControlSchemaTheTaskNamesWhichIsCreatedWhenMissing() throws Exception {
        run = new FakeMigrationRun(TaskSettings.parse("{\"ControlTablesSettings\":{\"ControlSchema\":\"dms_control\"}}"),
                Set.of());
        run.resumed = true;

        apply(change(false, List.of(List.of("4", "four")), List.of()));

        assertEquals("0/1000", applier.appliedThrough(run, target));
        assertEquals(1, count("\"dms_control\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE + "\""));
    }

    @Test
    void aPositionSavedUnderAnEarlierControlSchemaIsFoundAndMovedOnResume() throws Exception {
        run.resumed = true;
        apply(change(false, List.of(List.of("4", "four")), List.of()));
        run = new FakeMigrationRun(TaskSettings.parse("{\"ControlTablesSettings\":{\"ControlSchema\":\"dms_control\"}}"),
                Set.of());
        run.resumed = true;

        assertEquals("0/1000", applier.appliedThrough(run, target));

        String table = "\"" + RedshiftChangeApplier.CHECKPOINT_TABLE + "\"";
        assertEquals(0, count("\"public\"." + table));
        assertEquals(1, count("\"dms_control\"." + table));
        assertEquals("0/1000", applier.appliedThrough(run, target));
    }

    @Test
    void aRunThatDoesNotResumeForgetsThePositionInEverySchema() throws Exception {
        run.resumed = true;
        apply(change(false, List.of(List.of("4", "four")), List.of()));
        run = new FakeMigrationRun(TaskSettings.parse("{\"ControlTablesSettings\":{\"ControlSchema\":\"dms_control\"}}"),
                Set.of());

        assertEquals(null, applier.appliedThrough(run, target));

        assertEquals(0, count("\"public\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE + "\""));
    }

    @Test
    void aControlTableWithoutThisTasksPositionIsLeftAlone() throws Exception {
        execute("CREATE SCHEMA \"other\"");
        execute("CREATE TABLE \"other\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE
                + "\" (\"task_arn\" VARCHAR(2048), \"checkpoint\" VARCHAR(64))");
        execute("INSERT INTO \"other\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE
                + "\" VALUES ('arn:aws:dms:us-east-1:000000000000:task:OTHER', '0/9000')");
        // Another task's table, which this task can read but not change.
        execute("CREATE TRIGGER \"read_only\" BEFORE DELETE ON \"other\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE
                + "\" FOR EACH ROW CALL \"" + ReadOnly.class.getName() + "\"");

        assertEquals(null, applier.appliedThrough(run, target));
        run.resumed = true;
        assertEquals(null, applier.appliedThrough(run, target));

        assertEquals(1, count("\"other\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE + "\""));
    }

    /** Refuses every change, as a table the target user may only read does. */
    public static class ReadOnly implements Trigger {
        @Override
        public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
            throw new SQLException("permission denied");
        }
    }

    @Test
    void aTableOfAnotherShapeWhereThePositionIsKeptIsReportedNotReused() throws Exception {
        execute("CREATE TABLE \"public\".\"" + RedshiftChangeApplier.CHECKPOINT_TABLE
                + "\" (\"id\" INT PRIMARY KEY, \"note\" VARCHAR(10))");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> applier.appliedThrough(run, target));

        assertTrue(failure.getMessage().contains("task_arn"), failure.getMessage());
    }

    @Test
    void theWorkTableTakesTheDmsPrefix() throws Exception {
        apply(change(false, List.of(List.of("4", "four")), List.of()));

        assertTrue(tablesSeenByCopy.getFirst().startsWith("awsdms_changes"), tablesSeenByCopy.getFirst());
    }

    private int count(String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    @Test
    void aNullValueLoadsAsNullAndAnEmptyOneAsEmpty() throws Exception {
        apply(change(false, List.of(Arrays.asList("1", null), List.of("2", "")), List.of()));

        assertEquals(List.of("1=null", "2=", "3=three"), rows());
    }

    @Test
    void aValueWithQuotesCommasAndNewlinesSurvivesTheCsv() throws Exception {
        apply(change(false, List.of(List.of("1", "say \"hi\", then\nleave")), List.of()));

        assertEquals(List.of("1=say \"hi\", then\nleave", "2=two", "3=three"), rows());
    }

    @Test
    void aTruncateGoesBeforeTheChangesOfItsBatch() throws Exception {
        apply(change(true, List.of(List.of("9", "nine")), List.of()));

        assertEquals(List.of("9=nine"), rows());
    }

    @Test
    void applyingABatchAgainLeavesTheSameRows() throws Exception {
        TableChange change = change(false, List.of(List.of("2", "second"), List.of("4", "four")),
                List.of(List.of("3")));

        apply(change);
        List<String> once = rows();
        apply(change);

        assertEquals(once, rows());
    }

    @Test
    void theWorkTableIsDroppedAndTheStagedObjectsAreDeleted() throws Exception {
        apply(change(false, List.of(List.of("4", "four")), List.of()));

        assertEquals(1, tablesSeenByCopy.size());
        try (ResultSet tables = connection.getMetaData().getTables(null, "public", tablesSeenByCopy.getFirst(), null)) {
            assertTrue(!tables.next(), "the work table is still there");
        }
        verify(stager).deleteStagedKeys(anyString(), anyString(), anyString(), any(), anyList());
    }

    @Test
    void aFailureRollsBackEveryTableOfTheBatch() throws Exception {
        execute("DROP TABLE " + ORDERS);
        execute("CREATE TABLE " + ORDERS + " (\"id\" INT PRIMARY KEY, \"note\" VARCHAR(100))");
        execute("INSERT INTO " + ORDERS + " VALUES (1, 'one')");
        // The second change names a note too long for the column, which only fails once its insert runs.
        TableChange good = change(false, List.of(List.of("2", "second")), List.of(List.of("1")));
        TableChange bad = change(false, List.of(List.of("3", "x".repeat(101))), List.of());

        assertThrows(SQLException.class, () -> apply(good, bad));

        assertEquals(List.of("1=one"), rows());
        assertTrue(connection.getAutoCommit());
    }

    @Test
    void aChangeWithOnlyDeletesStagesNothing() throws Exception {
        apply(change(false, List.of(), List.of(List.of("1"), List.of("2"))));

        assertEquals(List.of("3=three"), rows());
        assertTrue(tablesSeenByCopy.isEmpty());
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void insertCsv(Connection connection, TargetTable work, String csv, boolean nullsAsEmpty)
            throws SQLException {
        List<String> columns = work.columns().stream().filter(column -> column.sourceName() != null)
                .map(TableTransformations.TargetColumn::name).toList();
        String sql = "INSERT INTO \"" + work.schema() + "\".\"" + work.table() + "\" ("
                + columns.stream().map(name -> "\"" + name + "\"").collect(Collectors.joining(", "))
                + ") VALUES (" + "?, ".repeat(columns.size() - 1) + "?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (List<String> record : parse(csv)) {
                for (int i = 0; i < columns.size(); i++) {
                    String value = record.get(i);
                    boolean character = Set.of(DmsDataType.Name.STRING, DmsDataType.Name.NCLOB)
                            .contains(work.columns().get(i).type().name());
                    statement.setString(i + 1, value == null && nullsAsEmpty && character ? "" : value);
                }
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    /** The records of a CSV whose fields are all quoted, or empty for NULL. */
    private static List<List<String>> parse(String csv) {
        List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        boolean wasQuoted = false;
        for (int i = 0; i < csv.length(); i++) {
            char c = csv.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
                wasQuoted = true;
            } else if (c == ',' || c == '\n') {
                record.add(wasQuoted ? field.toString() : null);
                field.setLength(0);
                wasQuoted = false;
                if (c == '\n') {
                    records.add(record);
                    record = new ArrayList<>();
                }
            } else {
                field.append(c);
            }
        }
        return records;
    }
}

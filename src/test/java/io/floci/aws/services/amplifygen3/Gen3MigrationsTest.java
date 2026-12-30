package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplifygen3.Gen3Migrations.Migration;
import io.floci.aws.services.amplifygen3.Gen3Migrations.Outcome;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3MigrationsTest {

    private static final Migration FIRST = new Migration("20260101000000_first", "create table a ()");
    private static final Migration SECOND = new Migration("20260102000000_second", "create table b ()");

    private final Gen3Branch branch = new Gen3Branch("000000000000", "us-east-1", "shop", "preview", "dev", "arn",
            "b1", "dev", 0, Gen3Branch.READY, null, List.of(), null, null, null, null);
    private final Gen3Databases databases = mock(Gen3Databases.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final PreparedStatement record = mock(PreparedStatement.class);
    private final ResultSet known = mock(ResultSet.class);
    private final Gen3Migrations migrations = new Gen3Migrations(databases);

    @TempDir
    Path folder;

    @BeforeEach
    void connect() throws SQLException {
        when(databases.connect(branch)).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(record);
        when(statement.executeQuery(anyString())).thenReturn(known);
    }

    @Test
    void eachNewFileRunsInATransactionOfItsOwnInTheOrderOfTheNames() throws IOException, SQLException {
        write(SECOND);
        write(FIRST);
        Files.writeString(folder.resolve("README.md"), "not SQL");

        assertEquals(new Outcome(List.of(FIRST.id(), SECOND.id()), List.of(), null), migrations.apply(branch, folder));

        InOrder order = inOrder(connection, statement, record);
        order.verify(statement).execute(contains("pg_advisory_lock"));
        order.verify(connection).setAutoCommit(false);
        order.verify(statement).execute(FIRST.sql());
        order.verify(record).executeUpdate();
        order.verify(connection).commit();
        order.verify(statement).execute(SECOND.sql());
        order.verify(record).executeUpdate();
        order.verify(connection).commit();
    }

    @Test
    void onlyADirectoryThatIsNotThereHasNoMigrations() throws IOException, SQLException {
        assertEquals(new Outcome(List.of(), List.of(), null), migrations.apply(branch, folder.resolve("none")));

        Path file = Files.writeString(folder.resolve("file"), "not a directory");
        assertThrows(IOException.class, () -> migrations.apply(branch, file));
    }

    @Test
    void aFileThatFailsEndsThemAndThoseBeforeItStay() throws IOException, SQLException {
        applied(FIRST);
        write(FIRST);
        write(SECOND);
        write(new Migration("20260103000000_third", "create table c ()"));
        when(statement.execute(SECOND.sql())).thenThrow(new SQLException("relation \"b\" already exists", "42P07"));

        assertEquals(new Outcome(List.of(), List.of(FIRST.id()), "migration '20260102000000_second' failed: "
                + "relation \"b\" already exists (SQLSTATE 42P07)"), migrations.apply(branch, folder));

        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(statement, never()).execute("create table c ()");
    }

    @Test
    void aSourceWithoutMigrationsLeavesOutTheAppliedOnes() throws IOException, SQLException {
        assertEquals(new Outcome(List.of(), List.of(), null), migrations.apply(branch, folder.resolve("none")));

        applied(FIRST);
        assertEquals("already-applied migration '20260101000000_first' is missing from the submitted stack",
                migrations.apply(branch, folder.resolve("none")).failure());
        verify(record, never()).executeUpdate();
    }

    @Test
    void filesThatDoNotFollowTheRulesAreRefusedTogether() {
        assertNull(refusal(FIRST, List.of(FIRST, SECOND)));
        assertEquals("migration 'first' does not follow the migration file name rule "
                + "<14-digit timestamp>_<description>.sql", refusal(null, List.of(new Migration("first", "x"))));
        assertEquals("migration '20260101000000_first' already applied with a different checksum",
                refusal(FIRST, List.of(new Migration(FIRST.id(), "create table a2 ()"))));
        assertEquals("migration '20260101000000_first' is out of order", refusal(SECOND, List.of(FIRST, SECOND)));
        assertEquals("migration '20260102000000_second' is empty",
                refusal(FIRST, List.of(FIRST, new Migration(SECOND.id(), " \n"))));
    }

    private static String refusal(Migration applied, List<Migration> submitted) {
        TreeMap<String, String> known = new TreeMap<>();
        if (applied != null) {
            known.put(applied.id(), applied.checksum());
        }
        return Gen3Migrations.refusal(submitted, known);
    }

    private void applied(Migration migration) throws SQLException {
        when(known.next()).thenReturn(true, false);
        when(known.getString(1)).thenReturn(migration.id());
        when(known.getString(2)).thenReturn(migration.checksum());
    }

    private void write(Migration migration) throws IOException {
        Files.writeString(folder.resolve(migration.id() + ".sql"), migration.sql());
    }
}

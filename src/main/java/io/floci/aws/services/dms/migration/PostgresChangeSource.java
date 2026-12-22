package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The replication slot and publication a run reads the changes of a PostgreSQL source through, and the rows it reads
 * back from the source. The slot decodes with {@code pgoutput} and keeps its position on the source, so a run resumes
 * from the first change it did not acknowledge.
 */
final class PostgresChangeSource implements ChangeSource {

    private static final Logger LOG = Logger.getLogger(PostgresChangeSource.class);
    private static final String PLUGIN = "pgoutput";

    private final BackendConnection backend;
    private final Connection connection;
    private final String slot;
    private final String publication;

    PostgresChangeSource(BackendConnection backend, String slot, String publication) throws SQLException {
        this.backend = backend;
        this.connection = backend.connection();
        this.slot = slot;
        this.publication = publication;
        try (Statement statement = connection.createStatement()) {
            statement.execute(PostgresSourceCatalog.ISO_DATE_STYLE);
            statement.execute("SET TimeZone TO 'UTC'");
        }
    }

    @Override
    public List<byte[]> peek(int limit) throws SQLException {
        List<byte[]> messages = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT data FROM pg_logical_slot_peek_binary_changes(CAST(? AS name), NULL::pg_lsn, ?, "
                        + "'proto_version', '1', 'publication_names', ?)")) {
            statement.setString(1, slot);
            statement.setInt(2, limit);
            statement.setString(3, publication);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    messages.add(rows.getBytes(1));
                }
            }
        }
        return messages;
    }

    @Override
    public void advance(String lsn) throws SQLException {
        advanceSlot(connection, slot, lsn);
    }

    /** Moves the slot's position forward to {@code lsn}. */
    static void advanceSlot(Connection connection, String slot, String lsn) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_replication_slot_advance(CAST(? AS name), CAST(? AS pg_lsn))")) {
            statement.setString(1, slot);
            statement.setString(2, lsn);
            statement.execute();
        }
    }

    @Override
    public Optional<List<String>> currentRow(ChangeTable table, List<String> key) throws SQLException {
        List<SourceColumn> columns = table.readColumns();
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(PostgresWire.quoteIdentifier(columns.get(i).name())).append("::text");
        }
        sql.append(" FROM ").append(PostgresWire.quoteIdentifier(table.name().schema())).append('.')
                .append(PostgresWire.quoteIdentifier(table.name().table())).append(" WHERE ");
        for (int i = 0; i < key.size(); i++) {
            if (i > 0) {
                sql.append(" AND ");
            }
            sql.append(PostgresWire.quoteIdentifier(columns.get(table.keyColumns().get(i)).name())).append("::text = ?");
        }
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < key.size(); i++) {
                statement.setString(i + 1, key.get(i));
            }
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                List<String> values = new ArrayList<>(columns.size());
                for (int i = 0; i < columns.size(); i++) {
                    values.add(rows.getString(i + 1));
                }
                return Optional.of(values);
            }
        }
    }

    @Override
    public void close() {
        try {
            backend.close();
        } catch (SQLException e) {
            LOG.warnv(e, "Could not close the connection to the source of replication slot {0}", slot);
        }
    }

    /** Fails unless the source decodes its log logically, which {@code rds.logical_replication} turns on in RDS. */
    static void requireLogicalReplication(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW wal_level")) {
            if (!result.next() || !"logical".equals(result.getString(1))) {
                throw new IllegalStateException("The source cannot capture changes: its wal_level is not logical."
                        + " Turn on rds.logical_replication in its parameter group and reboot it.");
            }
        }
    }

    /** The position the slot has confirmed, or empty when the source has no slot of that name. */
    static Optional<SlotState> slot(Connection connection, String slot) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT plugin, CAST(confirmed_flush_lsn AS text) FROM pg_replication_slots "
                        + "WHERE slot_name = ? AND database = current_database()")) {
            statement.setString(1, slot);
            try (ResultSet result = statement.executeQuery()) {
                return result.next()
                        ? Optional.of(new SlotState(result.getString(1), result.getString(2)))
                        : Optional.empty();
            }
        }
    }

    record SlotState(String plugin, String confirmedLsn) {
    }

    static void createSlot(Connection connection, String slot) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_create_logical_replication_slot(CAST(? AS name), '" + PLUGIN + "')")) {
            statement.setString(1, slot);
            statement.execute();
        }
    }

    static void dropSlot(Connection connection, String slot) throws SQLException {
        if (slot(connection, slot).isPresent()) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT pg_drop_replication_slot(CAST(? AS name))")) {
                statement.setString(1, slot);
                statement.execute();
            }
        }
    }

    /** Replaces the publication with one of {@code tables}, the tables whose changes the run replicates. */
    static void replacePublication(Connection connection, String publication, List<ChangeTable> tables)
            throws SQLException {
        String name = PostgresWire.quoteIdentifier(publication);
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP PUBLICATION IF EXISTS " + name);
            StringBuilder sql = new StringBuilder("CREATE PUBLICATION ").append(name);
            for (int i = 0; i < tables.size(); i++) {
                sql.append(i == 0 ? " FOR TABLE " : ", ")
                        .append(PostgresWire.quoteIdentifier(tables.get(i).name().schema())).append('.')
                        .append(PostgresWire.quoteIdentifier(tables.get(i).name().table()));
            }
            statement.execute(sql.toString());
        }
    }

    static void dropPublication(Connection connection, String publication) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP PUBLICATION IF EXISTS " + PostgresWire.quoteIdentifier(publication));
        }
    }

    /** Whether {@code lsn} is before {@code other}; both in PostgreSQL's {@code X/Y} form. */
    static boolean isBefore(String lsn, String other) {
        return parseLsn(lsn) < parseLsn(other);
    }

    static long parseLsn(String lsn) {
        int slash = lsn.indexOf('/');
        if (slash < 0) {
            throw new IllegalArgumentException("Not a PostgreSQL log sequence number: " + lsn);
        }
        try {
            return Long.parseUnsignedLong(lsn.substring(0, slash), 16) << 32
                    | Long.parseUnsignedLong(lsn.substring(slash + 1), 16);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Not a PostgreSQL log sequence number: " + lsn, e);
        }
    }
}

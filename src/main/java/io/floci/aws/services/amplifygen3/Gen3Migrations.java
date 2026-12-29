package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.postgresql.util.PSQLException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Applies the migrations of an app to the database of a branch (Amplify User Guide, "Tables and migrations"). */
@ApplicationScoped
public class Gen3Migrations {

    private static final String SUFFIX = ".sql";
    private static final Pattern NAME = Pattern.compile("[0-9]{14}_.+");
    /** Two deployments can name one branch, and each file is applied once. Any number does, the same for both. */
    private static final long LOCK = 0x616d706c696679L;

    private final Gen3Databases databases;

    @Inject
    public Gen3Migrations(Gen3Databases databases) {
        this.databases = databases;
    }

    /**
     * What came of the migrations of a deployment. Those applied before one that failed stay applied.
     *
     * @param failure why a migration was not applied, or null
     */
    record Outcome(List<String> applied, List<String> skipped, String failure) {
    }

    /** A file with SQL. {@code id} is its name without the ending. */
    record Migration(String id, String sql) {
        String checksum() {
            return Digests.sha256Hex(sql);
        }
    }

    /**
     * Applies the files of {@code folder} that the branch does not have yet, in the order of their names.
     *
     * @param folder where the migrations are, which need not exist
     * @throws IOException  when the migrations cannot be read
     * @throws SQLException when the database does not answer
     */
    Outcome apply(Gen3Branch branch, Path folder) throws IOException, SQLException {
        List<Migration> submitted = read(folder);
        try (Connection connection = databases.connect(branch); Statement statement = connection.createStatement()) {
            // A session's lock, which goes with the connection.
            statement.execute("SELECT pg_advisory_lock(" + LOCK + ")");
            SortedMap<String, String> known = known(statement);
            String refusal = refusal(submitted, known);
            if (refusal != null) {
                return new Outcome(List.of(), List.of(), refusal);
            }
            List<String> skipped = new ArrayList<>();
            List<String> applied = new ArrayList<>();
            connection.setAutoCommit(false);
            for (Migration migration : submitted) {
                if (known.containsKey(migration.id())) {
                    skipped.add(migration.id());
                    continue;
                }
                try {
                    apply(connection, migration);
                } catch (SQLException e) {
                    connection.rollback();
                    return new Outcome(applied, skipped, failure(migration, e));
                }
                applied.add(migration.id());
            }
            return new Outcome(applied, skipped, null);
        }
    }

    private static List<Migration> read(Path folder) throws IOException {
        if (Files.notExists(folder)) {
            return List.of();
        }
        if (!Files.isDirectory(folder)) {
            throw new IOException("The migrations directory is not a directory that can be read");
        }
        List<Path> files = filesIn(folder);
        SortedMap<String, Migration> migrations = new TreeMap<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            String id = name.substring(0, name.length() - SUFFIX.length());
            migrations.put(id, new Migration(id, new String(Files.readAllBytes(file), StandardCharsets.UTF_8)));
        }
        return List.copyOf(migrations.values());
    }

    static List<Path> filesIn(Path folder) throws IOException {
        try (Stream<Path> found = Files.list(folder)) {
            return found.filter(file -> Files.isRegularFile(file) && file.getFileName().toString().endsWith(SUFFIX))
                    .toList();
        }
    }

    /** The checksums of the migrations the branch has, by ID. */
    private static SortedMap<String, String> known(Statement statement) throws SQLException {
        SortedMap<String, String> known = new TreeMap<>();
        try (ResultSet rows = statement.executeQuery("SELECT name, checksum FROM amplify.migrations")) {
            while (rows.next()) {
                known.put(rows.getString(1), rows.getString(2));
            }
        }
        return known;
    }

    /** Why none of {@code submitted} may be applied to a branch that has {@code known}, or null. */
    static String refusal(List<Migration> submitted, SortedMap<String, String> known) {
        List<String> ids = submitted.stream().map(Migration::id).toList();
        for (Migration migration : submitted) {
            String subject = "migration '" + migration.id() + "'";
            String checksum = known.get(migration.id());
            if (!NAME.matcher(migration.id()).matches()) {
                return subject + " does not follow the migration file name rule "
                        + "<14-digit timestamp>_<description>.sql";
            }
            if (checksum != null && !checksum.equals(migration.checksum())) {
                return subject + " already applied with a different checksum";
            }
            if (checksum == null && migration.sql().isBlank()) {
                return subject + " is empty";
            }
            if (checksum == null && !known.isEmpty() && migration.id().compareTo(known.lastKey()) < 0) {
                return subject + " is out of order";
            }
        }
        return known.keySet().stream().filter(id -> !ids.contains(id)).findFirst()
                .map(id -> "already-applied migration '" + id + "' is missing from the submitted stack").orElse(null);
    }

    /** Runs a file and records it, both or neither. */
    private static void apply(Connection connection, Migration migration) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            // The driver would read {d ...} and the like in the SQL as its own.
            statement.setEscapeProcessing(false);
            // What the file before it set for the session is not for this one.
            statement.execute("RESET ALL");
            statement.execute(migration.sql());
        }
        try (PreparedStatement record = connection.prepareStatement(
                "INSERT INTO amplify.migrations (name, checksum, ddl) VALUES (?, ?, ?)")) {
            record.setString(1, migration.id());
            record.setString(2, migration.checksum());
            record.setString(3, migration.sql());
            record.executeUpdate();
        }
        try (Statement reload = connection.createStatement()) {
            // The Data API reads the schema anew once this is committed.
            reload.execute("NOTIFY pgrst, 'reload schema'");
        }
        connection.commit();
    }

    private static String failure(Migration migration, SQLException e) {
        String message = e instanceof PSQLException answered && answered.getServerErrorMessage() != null
                ? answered.getServerErrorMessage().getMessage() : e.getMessage();
        return "migration '" + migration.id() + "' failed: " + message
                + (e.getSQLState() == null ? "" : " (SQLSTATE " + e.getSQLState() + ")");
    }
}

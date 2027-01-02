package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.core.common.FileTrees;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Deletes the directories of tables that are gone. A mark next to a directory stays until all of it is deleted, so that
 * the next start can go on: after a kill, or on a system that does not delete open files. A directory that is being
 * filled has the mark too, so that the next start deletes what a kill left of it.
 */
public final class DynamoDbDeletedTables {

    private static final Logger LOG = Logger.getLogger(DynamoDbDeletedTables.class);
    private static final String MARK = ".gone";

    private DynamoDbDeletedTables() {
    }

    /** The next start deletes this directory, if it is not {@link #unmark}ed before. */
    public static void mark(Path directory) {
        try {
            Files.writeString(markOf(directory), "");
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to mark " + directory, e);
        }
    }

    public static void unmark(Path directory) {
        try {
            Files.deleteIfExists(markOf(directory));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to remove the mark of " + directory, e);
        }
    }

    private static Path markOf(Path directory) {
        return directory.resolveSibling(directory.getFileName() + MARK);
    }

    /** @throws UncheckedIOException when it cannot be marked. Then all of it stays, also after the next start. */
    public static void delete(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        mark(directory);
        try {
            FileTrees.delete(directory);
            Files.delete(markOf(directory));
        } catch (IOException e) {
            LOG.warnv("Could not delete all of {0}, the next start tries again: {1}", directory, e);
        }
    }

    /** Deletes what an earlier process left. */
    public static void finish(Path parent) {
        // Without a name before it, a mark would be one for the parent.
        try (DirectoryStream<Path> marks = Files.newDirectoryStream(parent, "[!.]*" + MARK)) {
            for (Path mark : marks) {
                String name = mark.getFileName().toString();
                Path directory = parent.resolve(name.substring(0, name.length() - MARK.length()));
                if (Files.exists(directory)) {
                    delete(directory);
                } else {
                    Files.delete(mark);
                }
            }
        } catch (IOException | UncheckedIOException e) {
            LOG.warnv(e, "Could not delete what is left of deleted tables in {0}", parent);
        }
    }
}

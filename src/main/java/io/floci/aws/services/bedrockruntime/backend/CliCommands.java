package io.floci.aws.services.bedrockruntime.backend;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

/**
 * Finds the cli backend's command the same way for the startup check and for launching it, so a
 * command that passes the check is the one that runs.
 */
public final class CliCommands {

    private static final String[] WINDOWS_EXECUTABLE_SUFFIXES = {"", ".exe", ".cmd", ".bat"};

    private CliCommands() {
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** True when the command names a file rather than a command to look up on {@code PATH}. */
    static boolean isPath(String command) {
        return command.contains("/") || command.contains(File.separator);
    }

    /**
     * The absolute path of the executable file the command names: the file itself when it is a path,
     * otherwise the first match on {@code path}. Relative paths, including relative {@code PATH}
     * entries, are resolved against Floci's working directory, since the command itself runs in a
     * per-request temporary directory.
     */
    public static Optional<Path> resolve(String command, String path) {
        try {
            if (isPath(command)) {
                return executable(Path.of(command));
            }
            if (path == null || path.isBlank()) {
                return Optional.empty();
            }
            String[] suffixes = isWindows() ? WINDOWS_EXECUTABLE_SUFFIXES : new String[] {""};
            for (String dir : path.split(File.pathSeparator)) {
                if (dir.isBlank()) {
                    continue;
                }
                for (String suffix : suffixes) {
                    Optional<Path> found = executable(Path.of(dir, command + suffix));
                    if (found.isPresent()) {
                        return found;
                    }
                }
            }
            return Optional.empty();
        } catch (InvalidPathException ignored) {
            // A command or PATH entry that is not a valid path names no file, so the command is not found;
            // the startup check reports that.
            return Optional.empty();
        }
    }

    private static Optional<Path> executable(Path candidate) {
        return Files.isRegularFile(candidate) && Files.isExecutable(candidate)
                ? Optional.of(candidate.toAbsolutePath().normalize()) : Optional.empty();
    }
}
